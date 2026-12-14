#!/usr/bin/env bash
# ShardSearch on AWS: S3 for segments, EC2 for the indexer, shard replicas, broker and a benchmark
# client, CloudWatch for metrics. Every instance is tagged Project=shardsearch.
#
#   scripts/aws/cluster.sh index-local DUMP [SHARDS]   # index on this machine, upload to S3 (small dumps)
#   scripts/aws/cluster.sh index-remote [SHARDS]       # index full English Wikipedia on an EC2 box:
#                                                      #   download dump, index, build query log, upload,
#                                                      #   self-terminate (watch: index-status)
#   scripts/aws/cluster.sh index-status                # progress log of the remote indexer
#   scripts/aws/cluster.sh up                          # SHARDS x REPLICAS shard servers + broker
#   scripts/aws/cluster.sh bench [CLIENTS]             # load test from a client inside the VPC
#   scripts/aws/cluster.sh failure [CLIENTS]           # load test; kills shard 0 replica 0 halfway
#   scripts/aws/cluster.sh results                     # download bench results to bench-results/aws/
#   scripts/aws/cluster.sh status                      # instances, broker health and metrics
#   scripts/aws/cluster.sh down                        # terminate everything (keeps the S3 bucket)
#
# Settings (env): AWS_REGION (from `aws configure`), BUCKET (shardsearch-<account>-<region>),
# SHARDS (8), REPLICAS (2), SHARD_TYPE (m6i.large), SHARD_HEAP (4g), BROKER_TYPE (c6i.large),
# CLIENT_TYPE (c6i.xlarge), INDEXER_TYPE (c6i.4xlarge), DUMP_URL (enwiki pages-articles),
# URL_PREFIX (https://en.wikipedia.org/?curid=), INSTANCE_PROFILE (use an existing instance
# profile instead of creating one), KEY_NAME (optional, for ssh).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
export AWS_REGION="${AWS_REGION:-$(aws configure get region 2>/dev/null || echo us-east-1)}"
export AWS_DEFAULT_REGION="$AWS_REGION"
export AWS_PAGER=""
ACCOUNT="$(aws sts get-caller-identity --query Account --output text)"
BUCKET="${BUCKET:-shardsearch-$ACCOUNT-$AWS_REGION}"
SHARDS="${SHARDS:-8}"
REPLICAS="${REPLICAS:-2}"
SHARD_TYPE="${SHARD_TYPE:-m6i.large}"
SHARD_HEAP="${SHARD_HEAP:-4g}"
BROKER_TYPE="${BROKER_TYPE:-c6i.large}"
CLIENT_TYPE="${CLIENT_TYPE:-c6i.xlarge}"
INDEXER_TYPE="${INDEXER_TYPE:-c6i.4xlarge}"
DUMP_URL="${DUMP_URL:-https://dumps.wikimedia.org/enwiki/latest/enwiki-latest-pages-articles.xml.bz2}"
URL_PREFIX="${URL_PREFIX:-https://en.wikipedia.org/?curid=}"
TAG="shardsearch"
ROLE="shardsearch-node"
INSTANCE_PROFILE="${INSTANCE_PROFILE:-}"
SG_NAME="shardsearch-sg"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"

log() { echo "[$(date +%H:%M:%S)] $*"; }

ami() {
  aws ssm get-parameter --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64 \
    --query Parameter.Value --output text
}

ensure_bucket() {
  if ! aws s3api head-bucket --bucket "$BUCKET" >/dev/null 2>&1; then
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

build_and_upload_jars() {
  (cd "$ROOT" && ./mvnw -q -B package -DskipTests)
  ensure_bucket
  for j in shard/target/shardsearch-shard.jar broker/target/shardsearch-broker.jar \
           ingest/target/shardsearch-indexer.jar bench/target/shardsearch-bench.jar; do
    aws s3 cp "$ROOT/$j" "s3://$BUCKET/jars/" --only-show-errors
  done
}

ensure_role() {
  if [[ -n "$INSTANCE_PROFILE" ]]; then
    PROFILE="$INSTANCE_PROFILE"; return
  fi
  PROFILE="$ROLE"
  if ! aws iam get-role --role-name "$ROLE" >/dev/null 2>&1; then
    log "creating IAM role $ROLE (bucket read/write, CloudWatch metrics)"
    aws iam create-role --role-name "$ROLE" --assume-role-policy-document '{
      "Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}' >/dev/null
    aws iam create-instance-profile --instance-profile-name "$ROLE" >/dev/null
    aws iam add-role-to-instance-profile --instance-profile-name "$ROLE" --role-name "$ROLE"
    sleep 15 # IAM is eventually consistent
  fi
  # (re)apply the policy so older roles pick up new permissions
  aws iam put-role-policy --role-name "$ROLE" --policy-name shardsearch-access --policy-document "{
    \"Version\":\"2012-10-17\",\"Statement\":[
      {\"Effect\":\"Allow\",\"Action\":[\"s3:GetObject\",\"s3:PutObject\",\"s3:ListBucket\",\"s3:DeleteObject\"],
       \"Resource\":[\"arn:aws:s3:::$BUCKET\",\"arn:aws:s3:::$BUCKET/*\"]},
      {\"Effect\":\"Allow\",\"Action\":[\"cloudwatch:PutMetricData\"],\"Resource\":\"*\"}]}"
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
    # gRPC and HTTP stay inside the group; HTTP 8080 and ssh also from the caller
    aws ec2 authorize-security-group-ingress --group-id "$sg" --protocol tcp --port 7000 --source-group "$sg" >/dev/null
    aws ec2 authorize-security-group-ingress --group-id "$sg" --protocol tcp --port 8080 --source-group "$sg" >/dev/null
    aws ec2 authorize-security-group-ingress --group-id "$sg" --protocol tcp --port 8080 --cidr "$my_ip" >/dev/null
    aws ec2 authorize-security-group-ingress --group-id "$sg" --protocol tcp --port 22 --cidr "$my_ip" >/dev/null
  fi
  SG="$sg"
}

prepare() {
  ensure_bucket
  ensure_role
  ensure_sg
  AMI=$(ami)
  TMP=$(mktemp -d)
}

launch() { # type role user-data-file name [disk-gb] [terminate-on-shutdown]
  local key=() extra=()
  [[ -n "${KEY_NAME:-}" ]] && key=(--key-name "$KEY_NAME")
  [[ "${6:-}" == "terminate" ]] && extra=(--instance-initiated-shutdown-behavior terminate)
  aws ec2 run-instances --image-id "$AMI" --instance-type "$1" --count 1 \
    --iam-instance-profile Name="$PROFILE" --security-group-ids "$SG" "${key[@]}" "${extra[@]}" \
    --user-data "file://$3" \
    --block-device-mappings "DeviceName=/dev/xvda,Ebs={VolumeSize=${5:-30},VolumeType=gp3,Throughput=250}" \
    --tag-specifications "ResourceType=instance,Tags=[{Key=Project,Value=$TAG},{Key=Role,Value=$2},{Key=Name,Value=$TAG-$4}]" \
    --query 'Instances[0].InstanceId' --output text
}

private_ip() { aws ec2 describe-instances --instance-ids "$1" --query 'Reservations[0].Instances[0].PrivateIpAddress' --output text; }

common_head() { # jar...
  echo '#!/bin/bash'
  echo 'set -euxo pipefail'
  echo 'dnf install -y java-21-amazon-corretto-headless'
  echo 'mkdir -p /opt/shardsearch /data'
  for j in "$@"; do echo "aws s3 cp s3://$BUCKET/jars/$j /opt/shardsearch/$j --only-show-errors"; done
}

# ------------------------------------------------------------------------------------- indexing

cmd_index_local() {
  local dump="$1" shards="${2:-$SHARDS}" out="$ROOT/data/aws-index"
  build_and_upload_jars
  rm -rf "$out"
  log "indexing $dump into $shards shards"
  "$JAVA" -Xmx"${INDEX_HEAP:-8g}" -jar "$ROOT/ingest/target/shardsearch-indexer.jar" index \
    --dump "$dump" --out "$out" --shards "$shards" --threads "${THREADS:-$(nproc)}" --ram-mb "${RAM_MB:-2048}"
  aws s3 rm "s3://$BUCKET/index/" --recursive --only-show-errors || true
  "$JAVA" -cp "$ROOT/shard/target/shardsearch-shard.jar" io.shardsearch.shard.S3SegmentStore upload "$out" "s3://$BUCKET/index"
  "$JAVA" -jar "$ROOT/bench/target/shardsearch-bench.jar" querylog --index "$out/shard-0" \
    --out-file "$out/queries.tsv" --n 2000 --out "$out/bench"
  aws s3 cp "$out/queries.tsv" "s3://$BUCKET/bench/queries.tsv" --only-show-errors
  aws s3 cp "$out/index-report.txt" "s3://$BUCKET/bench/index-report.txt" --only-show-errors
  log "done"
}

cmd_index_remote() {
  local shards="${1:-$SHARDS}"
  build_and_upload_jars
  prepare
  {
    common_head shardsearch-indexer.jar shardsearch-shard.jar shardsearch-bench.jar
    cat <<EOS
exec > >(tee /var/log/indexer.log) 2>&1
dnf install -y lbzip2 || dnf install -y pbzip2 || true
progress() { echo "[\$(date -u +%H:%M:%S)] \$*" >> /data/progress.log; aws s3 cp /data/progress.log s3://$BUCKET/bench/indexer-progress.log --only-show-errors || true; }
trap 'progress "FAILED (see /var/log/indexer.log)"; aws s3 cp /var/log/indexer.log s3://$BUCKET/bench/indexer.log; shutdown -h now' ERR
cd /data
progress "downloading $DUMP_URL"
curl -fsSL --retry 5 -o dump.xml.bz2 "$DUMP_URL"
progress "downloaded \$(du -h dump.xml.bz2 | cut -f1); indexing into $shards shards"
DECOMP="bzip2 -dc"; command -v lbzip2 && DECOMP="lbzip2 -dc -n \$(nproc)"
mkfifo dump.xml
\$DECOMP dump.xml.bz2 > dump.xml &
MEM_MB=\$(awk '/MemTotal/ {print int(\$2/1024)}' /proc/meminfo)
java -Xmx\$((MEM_MB * 3 / 4))m -jar /opt/shardsearch/shardsearch-indexer.jar index --dump /data/dump.xml \
  --out /data/index --shards $shards --threads \$(nproc) --ram-mb \$((MEM_MB / 3)) 2>&1 | grep -v queued || true
test -f /data/index/shard-$((shards - 1))/MANIFEST
progress "indexed: \$(grep -E 'documents|elapsed|index size' /data/index/index-report.txt | tr '\n' ';')"
aws s3 rm s3://$BUCKET/index/ --recursive --only-show-errors || true
java -cp /opt/shardsearch/shardsearch-shard.jar io.shardsearch.shard.S3SegmentStore upload /data/index s3://$BUCKET/index
java -jar /opt/shardsearch/shardsearch-bench.jar querylog --index /data/index/shard-0 --out-file /data/queries.tsv --n 2000 --out /data/bench
for s in \$(seq 0 $((shards - 1))); do
  java -cp /opt/shardsearch/shardsearch-indexer.jar io.shardsearch.ingest.Indexer index-stats --index /data/index/shard-\$s >> /data/index-size.txt
done
aws s3 cp /data/queries.tsv s3://$BUCKET/bench/queries.tsv --only-show-errors
aws s3 cp /data/index/index-report.txt s3://$BUCKET/bench/index-report.txt --only-show-errors
aws s3 cp /data/index-size.txt s3://$BUCKET/bench/index-size.txt --only-show-errors
aws s3 cp /var/log/indexer.log s3://$BUCKET/bench/indexer.log --only-show-errors
progress "DONE: index and query log uploaded"
shutdown -h now
EOS
  } > "$TMP/indexer.sh"
  aws s3 rm "s3://$BUCKET/bench/indexer-progress.log" --only-show-errors 2>/dev/null || true
  local id; id=$(launch "$INDEXER_TYPE" indexer "$TMP/indexer.sh" indexer 400 terminate)
  log "indexer $id ($INDEXER_TYPE) launched; it terminates itself when done. Follow with: $0 index-status"
}

cmd_index_status() {
  aws s3 cp "s3://$BUCKET/bench/indexer-progress.log" - 2>/dev/null || echo "no progress yet (instance still booting?)"
}

# ------------------------------------------------------------------------------------- cluster

cmd_up() {
  aws s3 ls "s3://$BUCKET/index/shard-0/MANIFEST" >/dev/null || { echo "no index in s3://$BUCKET/index (run index-remote or index-local)"; exit 1; }
  build_and_upload_jars
  prepare
  local ids=() spec=""
  for ((s = 0; s < SHARDS; s++)); do
    {
      common_head shardsearch-shard.jar
      cat <<EOS
cat > /etc/systemd/system/shardsearch.service <<UNIT
[Unit]
Description=ShardSearch shard $s
After=network-online.target
[Service]
ExecStart=/usr/bin/java -Xmx$SHARD_HEAP -XX:+UseZGC -jar /opt/shardsearch/shardsearch-shard.jar --s3 s3://$BUCKET/index/shard-$s --cache /data --port 7000
Restart=always
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now shardsearch
EOS
    } > "$TMP/shard-$s.sh"
    local group=""
    for ((r = 0; r < REPLICAS; r++)); do
      local id; id=$(launch "$SHARD_TYPE" shard "$TMP/shard-$s.sh" "shard$s-r$r" 60)
      ids+=("$id")
      local ip; ip=$(private_ip "$id")
      group+="${group:+,}$ip:7000"
      log "shard $s replica $r: $id ($ip)"
    done
    spec+="${spec:+;}$group"
  done
  {
    common_head shardsearch-broker.jar
    cat <<EOS
cat > /etc/systemd/system/shardsearch.service <<UNIT
[Unit]
Description=ShardSearch broker
After=network-online.target
[Service]
ExecStart=/usr/bin/java -Xmx2g -jar /opt/shardsearch/shardsearch-broker.jar --port 8080 --shards "$spec" --url-prefix $URL_PREFIX --cloudwatch-namespace ShardSearch --cluster-name $TAG
Restart=always
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now shardsearch
EOS
  } > "$TMP/broker.sh"
  local bid; bid=$(launch "$BROKER_TYPE" broker "$TMP/broker.sh" broker 20)
  log "broker: $bid"
  aws ec2 wait instance-running --instance-ids "${ids[@]}" "$bid"
  local pub; pub=$(aws ec2 describe-instances --instance-ids "$bid" --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)
  log "waiting for http://$pub:8080/api/health to report ok (replicas download segments from S3 first)"
  local t0=$SECONDS
  for _ in $(seq 1 180); do
    if curl -sf --max-time 3 "http://$pub:8080/api/health" | grep -q '"status":"ok"'; then
      log "cluster up in $((SECONDS - t0)) s after instances started: http://$pub:8080/"; return 0
    fi
    sleep 10
  done
  log "broker not healthy yet; check: $0 status"
}

broker_private_ip() {
  aws ec2 describe-instances --filters Name=tag:Project,Values="$TAG" Name=tag:Role,Values=broker \
    Name=instance-state-name,Values=running --query 'Reservations[0].Instances[0].PrivateIpAddress' --output text
}

launch_client() { # name clients seconds
  prepare
  local bip; bip=$(broker_private_ip)
  [[ "$bip" != "None" ]] || { echo "no running broker (run: $0 up)"; exit 1; }
  aws s3 ls "s3://$BUCKET/bench/queries.tsv" >/dev/null || { echo "no s3://$BUCKET/bench/queries.tsv"; exit 1; }
  aws s3 rm "s3://$BUCKET/bench/$1-started" --only-show-errors 2>/dev/null || true
  {
    common_head shardsearch-bench.jar
    cat <<EOS
exec > >(tee /var/log/bench.log) 2>&1
trap 'aws s3 cp /var/log/bench.log s3://$BUCKET/bench/$1-client.log; shutdown -h now' EXIT
aws s3 cp s3://$BUCKET/bench/queries.tsv /data/queries.tsv --only-show-errors
until curl -sf http://$bip:8080/api/health | grep -q '"status":"ok"'; do sleep 5; done
echo started | aws s3 cp - s3://$BUCKET/bench/$1-started
java -Xmx4g -jar /opt/shardsearch/shardsearch-bench.jar http-load --url http://$bip:8080 --queries /data/queries.tsv \
  --clients $2 --seconds $3 --warmup 15 --name $1 --out /data/results
curl -s http://$bip:8080/api/metrics > /data/results/$1-broker-metrics.json || true
aws s3 cp /data/results s3://$BUCKET/bench/results/ --recursive --only-show-errors
EOS
  } > "$TMP/client.sh"
  local id; id=$(launch "$CLIENT_TYPE" client "$TMP/client.sh" "client-$1" 20 terminate)
  log "bench client $id: $2 clients x $3 s against broker $bip; results land in s3://$BUCKET/bench/results/ ($0 results)"
}

cmd_bench() {
  launch_client cluster "${1:-1,8,32,64}" "${BENCH_SECONDS:-60}"
}

cmd_failure() {
  local clients="${1:-32}" secs="${BENCH_SECONDS:-120}"
  launch_client failure "$clients" "$secs"
  log "waiting for the client to start measuring"
  until aws s3 ls "s3://$BUCKET/bench/failure-started" >/dev/null 2>&1; do sleep 5; done
  sleep $((15 + secs / 2)) # warm-up + half the run
  local victim; victim=$(aws ec2 describe-instances --filters Name=tag:Name,Values="$TAG-shard0-r0" \
    Name=instance-state-name,Values=running --query 'Reservations[0].Instances[0].InstanceId' --output text)
  log "terminating shard 0 replica 0 ($victim) mid-run"
  aws ec2 terminate-instances --instance-ids "$victim" >/dev/null
  log "done; the run ends in ~$((secs / 2)) s. Then: $0 results"
}

cmd_results() {
  mkdir -p "$ROOT/bench-results/aws"
  aws s3 cp "s3://$BUCKET/bench/" "$ROOT/bench-results/aws/" --recursive --only-show-errors
  ls -la "$ROOT/bench-results/aws" "$ROOT/bench-results/aws/results" 2>/dev/null
  cat "$ROOT"/bench-results/aws/results/*.txt 2>/dev/null || true
}

instances() { # states
  aws ec2 describe-instances --filters Name=tag:Project,Values="$TAG" Name=instance-state-name,Values="$1" \
    --query 'Reservations[].Instances[].[InstanceId,Tags[?Key==`Name`]|[0].Value,InstanceType,PrivateIpAddress,PublicIpAddress,State.Name]' \
    --output text
}

cmd_status() {
  instances pending,running,stopping,stopped
  local pub; pub=$(aws ec2 describe-instances --filters Name=tag:Project,Values="$TAG" Name=tag:Role,Values=broker \
    Name=instance-state-name,Values=running --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)
  if [[ "$pub" != "None" ]]; then
    echo "broker: http://$pub:8080/"
    curl -s --max-time 5 "http://$pub:8080/api/health" && echo
    curl -s --max-time 5 "http://$pub:8080/api/metrics" && echo
  fi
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
  index-local) shift; cmd_index_local "$@" ;;
  index-remote) shift; cmd_index_remote "$@" ;;
  index-status) cmd_index_status ;;
  up) cmd_up ;;
  bench) shift; cmd_bench "$@" ;;
  failure) shift; cmd_failure "$@" ;;
  results) cmd_results ;;
  status) cmd_status ;;
  down) cmd_down ;;
  *) sed -n '2,24p' "$0"; exit 2 ;;
esac
