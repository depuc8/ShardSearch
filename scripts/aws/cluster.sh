#!/usr/bin/env bash
# ShardSearch on AWS: S3 for segments, EC2 for shard replicas and the broker, CloudWatch metrics.
#
#   scripts/aws/cluster.sh index  DUMP [SHARDS]  # build an index locally and upload it to S3
#   scripts/aws/cluster.sh up                    # bring up SHARDS x REPLICAS shard servers + broker
#   scripts/aws/cluster.sh status                # instances and the broker's /api/health
#   scripts/aws/cluster.sh down                  # terminate everything except the S3 bucket
#
# Settings (env): AWS_REGION (us-east-1), BUCKET (shardsearch-<account>-<region>), SHARDS (4),
# REPLICAS (2), SHARD_TYPE (r6i.large), BROKER_TYPE (c6i.large), SHARD_HEAP (12g),
# URL_PREFIX (https://en.wikipedia.org/?curid=), KEY_NAME (optional, for ssh).
# Needs: aws CLI v2 with credentials allowed to manage EC2, IAM, S3 and CloudWatch; java 21.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
export AWS_REGION="${AWS_REGION:-us-east-1}"
export AWS_PAGER=""
ACCOUNT="$(aws sts get-caller-identity --query Account --output text)"
BUCKET="${BUCKET:-shardsearch-$ACCOUNT-$AWS_REGION}"
SHARDS="${SHARDS:-4}"
REPLICAS="${REPLICAS:-2}"
SHARD_TYPE="${SHARD_TYPE:-r6i.large}"
BROKER_TYPE="${BROKER_TYPE:-c6i.large}"
SHARD_HEAP="${SHARD_HEAP:-12g}"
URL_PREFIX="${URL_PREFIX:-https://en.wikipedia.org/?curid=}"
TAG="shardsearch"
ROLE="shardsearch-node"
SG_NAME="shardsearch-sg"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"

log() { echo "[$(date +%H:%M:%S)] $*"; }

ami() {
  aws ssm get-parameter --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64 \
    --query Parameter.Value --output text
}

ensure_bucket() {
  if ! aws s3api head-bucket --bucket "$BUCKET" 2>/dev/null; then
    log "creating bucket s3://$BUCKET"
    if [[ "$AWS_REGION" == "us-east-1" ]]; then
      aws s3api create-bucket --bucket "$BUCKET" >/dev/null
    else
      aws s3api create-bucket --bucket "$BUCKET" --create-bucket-configuration LocationConstraint="$AWS_REGION" >/dev/null
    fi
    aws s3api put-public-access-block --bucket "$BUCKET" --public-access-block-configuration \
      BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
  fi
}

build_jars() {
  (cd "$ROOT" && ./mvnw -q -B package -DskipTests)
}

cmd_index() {
  local dump="$1" shards="${2:-$SHARDS}" out="$ROOT/data/aws-index"
  build_jars
  ensure_bucket
  rm -rf "$out"
  log "indexing $dump into $shards shards"
  "$JAVA" -Xmx"${INDEX_HEAP:-12g}" -jar "$ROOT/ingest/target/shardsearch-indexer.jar" index \
    --dump "$dump" --out "$out" --shards "$shards" --threads "${THREADS:-$(nproc)}" --ram-mb "${RAM_MB:-4096}"
  log "uploading to s3://$BUCKET/index/ (MANIFEST last in every shard)"
  aws s3 rm "s3://$BUCKET/index/" --recursive >/dev/null || true
  "$JAVA" -cp "$ROOT/shard/target/shardsearch-shard.jar" io.shardsearch.shard.S3SegmentStore upload "$out" "s3://$BUCKET/index"
}

ensure_role() {
  if ! aws iam get-role --role-name "$ROLE" >/dev/null 2>&1; then
    log "creating IAM role $ROLE (read the bucket, put CloudWatch metrics)"
    aws iam create-role --role-name "$ROLE" --assume-role-policy-document '{
      "Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}' >/dev/null
    aws iam put-role-policy --role-name "$ROLE" --policy-name shardsearch-access --policy-document "{
      \"Version\":\"2012-10-17\",\"Statement\":[
        {\"Effect\":\"Allow\",\"Action\":[\"s3:GetObject\",\"s3:ListBucket\"],
         \"Resource\":[\"arn:aws:s3:::$BUCKET\",\"arn:aws:s3:::$BUCKET/*\"]},
        {\"Effect\":\"Allow\",\"Action\":[\"cloudwatch:PutMetricData\"],\"Resource\":\"*\"}]}"
    aws iam create-instance-profile --instance-profile-name "$ROLE" >/dev/null
    aws iam add-role-to-instance-profile --instance-profile-name "$ROLE" --role-name "$ROLE"
    sleep 10 # IAM is eventually consistent
  fi
}

ensure_sg() {
  local vpc sg my_ip
  vpc=$(aws ec2 describe-vpcs --filters Name=isDefault,Values=true --query 'Vpcs[0].VpcId' --output text)
  sg=$(aws ec2 describe-security-groups --filters Name=group-name,Values="$SG_NAME" Name=vpc-id,Values="$vpc" \
    --query 'SecurityGroups[0].GroupId' --output text 2>/dev/null || true)
  if [[ -z "$sg" || "$sg" == "None" ]]; then
    sg=$(aws ec2 create-security-group --group-name "$SG_NAME" --description "ShardSearch cluster" --vpc-id "$vpc" \
      --query GroupId --output text)
    my_ip="$(curl -s https://checkip.amazonaws.com)/32"
    # gRPC between broker and shards stays inside the group; HTTP 8080 (and ssh) only from the caller
    aws ec2 authorize-security-group-ingress --group-id "$sg" --protocol tcp --port 7000 --source-group "$sg" >/dev/null
    aws ec2 authorize-security-group-ingress --group-id "$sg" --protocol tcp --port 8080 --cidr "$my_ip" >/dev/null
    aws ec2 authorize-security-group-ingress --group-id "$sg" --protocol tcp --port 22 --cidr "$my_ip" >/dev/null
  fi
  echo "$sg"
}

user_data_common() {
  cat <<EOS
#!/bin/bash
set -euxo pipefail
dnf install -y java-21-amazon-corretto-headless
mkdir -p /opt/shardsearch /var/lib/shardsearch
aws s3 cp s3://$BUCKET/jars/$1 /opt/shardsearch/$1
EOS
}

shard_user_data() { # shard
  user_data_common shardsearch-shard.jar
  cat <<EOS
cat > /etc/systemd/system/shardsearch.service <<UNIT
[Unit]
Description=ShardSearch shard $1
After=network-online.target
[Service]
ExecStart=/usr/bin/java -Xmx$SHARD_HEAP -XX:+UseZGC -jar /opt/shardsearch/shardsearch-shard.jar --s3 s3://$BUCKET/index/shard-$1 --cache /var/lib/shardsearch --port 7000
Restart=always
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now shardsearch
EOS
}

broker_user_data() { # spec
  user_data_common shardsearch-broker.jar
  cat <<EOS
cat > /etc/systemd/system/shardsearch.service <<UNIT
[Unit]
Description=ShardSearch broker
After=network-online.target
[Service]
ExecStart=/usr/bin/java -Xmx2g -jar /opt/shardsearch/shardsearch-broker.jar --port 8080 --shards "$1" --url-prefix $URL_PREFIX --cloudwatch-namespace ShardSearch --cluster-name $TAG
Restart=always
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now shardsearch
EOS
}

launch() { # type role user-data-file extra-tag-value
  local key=()
  [[ -n "${KEY_NAME:-}" ]] && key=(--key-name "$KEY_NAME")
  aws ec2 run-instances --image-id "$AMI" --instance-type "$1" --count 1 \
    --iam-instance-profile Name="$ROLE" --security-group-ids "$SG" "${key[@]}" \
    --user-data "file://$3" \
    --block-device-mappings 'DeviceName=/dev/xvda,Ebs={VolumeSize=100,VolumeType=gp3}' \
    --tag-specifications "ResourceType=instance,Tags=[{Key=Project,Value=$TAG},{Key=Role,Value=$2},{Key=Name,Value=$TAG-$4}]" \
    --query 'Instances[0].InstanceId' --output text
}

cmd_up() {
  build_jars
  ensure_bucket
  aws s3 ls "s3://$BUCKET/index/shard-0/MANIFEST" >/dev/null || { echo "no index in s3://$BUCKET/index (run: $0 index DUMP)"; exit 1; }
  aws s3 cp "$ROOT/shard/target/shardsearch-shard.jar" "s3://$BUCKET/jars/" >/dev/null
  aws s3 cp "$ROOT/broker/target/shardsearch-broker.jar" "s3://$BUCKET/jars/" >/dev/null
  ensure_role
  SG=$(ensure_sg)
  AMI=$(ami)
  local tmp ids=() spec=""
  tmp=$(mktemp -d)
  for ((s = 0; s < SHARDS; s++)); do
    shard_user_data "$s" > "$tmp/shard-$s.sh"
    local group=""
    for ((r = 0; r < REPLICAS; r++)); do
      local id; id=$(launch "$SHARD_TYPE" shard "$tmp/shard-$s.sh" "shard$s-r$r")
      ids+=("$id")
      local ip; ip=$(aws ec2 describe-instances --instance-ids "$id" --query 'Reservations[0].Instances[0].PrivateIpAddress' --output text)
      group+="${group:+,}$ip:7000"
      log "shard $s replica $r: $id ($ip)"
    done
    spec+="${spec:+;}$group"
  done
  broker_user_data "$spec" > "$tmp/broker.sh"
  local bid; bid=$(launch "$BROKER_TYPE" broker "$tmp/broker.sh" broker)
  log "broker: $bid, shards spec $spec"
  aws ec2 wait instance-running --instance-ids "${ids[@]}" "$bid"
  local pub; pub=$(aws ec2 describe-instances --instance-ids "$bid" --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)
  log "waiting for the broker at http://$pub:8080 (shards download their segments from S3 first)"
  for _ in $(seq 1 120); do
    if curl -sf "http://$pub:8080/api/health" | grep -q '"status":"ok"'; then
      log "cluster up: http://$pub:8080/"; return 0
    fi
    sleep 10
  done
  log "broker not healthy yet; check: $0 status"
}

instances() { # state filter
  aws ec2 describe-instances --filters Name=tag:Project,Values="$TAG" Name=instance-state-name,Values="$1" \
    --query 'Reservations[].Instances[].[InstanceId,Tags[?Key==`Name`]|[0].Value,InstanceType,PrivateIpAddress,PublicIpAddress,State.Name]' \
    --output text
}

cmd_status() {
  instances pending,running,stopping,stopped
  local pub; pub=$(aws ec2 describe-instances --filters Name=tag:Project,Values="$TAG" Name=tag:Role,Values=broker \
    Name=instance-state-name,Values=running --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)
  [[ "$pub" != "None" ]] && curl -s "http://$pub:8080/api/health" && echo && curl -s "http://$pub:8080/api/metrics" && echo
}

cmd_down() {
  local ids; ids=$(instances pending,running,stopping,stopped | awk '{print $1}')
  if [[ -n "$ids" ]]; then
    log "terminating $(echo "$ids" | wc -l) instances"
    aws ec2 terminate-instances --instance-ids $ids >/dev/null
    aws ec2 wait instance-terminated --instance-ids $ids
  fi
  local sg; sg=$(aws ec2 describe-security-groups --filters Name=group-name,Values="$SG_NAME" --query 'SecurityGroups[0].GroupId' --output text 2>/dev/null || true)
  [[ -n "$sg" && "$sg" != "None" ]] && aws ec2 delete-security-group --group-id "$sg" && log "deleted $sg"
  log "down. Segments remain in s3://$BUCKET (delete with: aws s3 rb s3://$BUCKET --force)"
}

case "${1:-}" in
  index) shift; cmd_index "$@" ;;
  up) cmd_up ;;
  status) cmd_status ;;
  down) cmd_down ;;
  *) sed -n '2,15p' "$0"; exit 2 ;;
esac
