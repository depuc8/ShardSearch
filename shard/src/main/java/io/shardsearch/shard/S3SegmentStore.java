package io.shardsearch.shard;

import io.shardsearch.index.IndexManifest;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Moves immutable index directories between local disk and S3 ({@code s3://bucket/prefix/shard-N/}).
 *
 * <p>Because segments are never modified after they are written, replication is a file copy:
 * upload once after indexing, download on every replica at startup. The MANIFEST is uploaded
 * last and downloaded last, so a half-finished upload is never mistaken for a complete index;
 * the CRC32s in each segment's meta are verified when the shard opens the files.
 */
public final class S3SegmentStore implements AutoCloseable {

    private final S3Client s3;

    public S3SegmentStore() {
        this.s3 = S3Client.builder().httpClient(UrlConnectionHttpClient.create()).build();
    }

    public S3SegmentStore(S3Client s3) {
        this.s3 = s3;
    }

    /** Parsed {@code s3://bucket/key/prefix}. */
    public record S3Location(String bucket, String prefix) {
        public static S3Location parse(String uri) {
            URI u = URI.create(uri);
            if (!"s3".equals(u.getScheme())) {
                throw new IllegalArgumentException("not an s3:// uri: " + uri);
            }
            String p = u.getPath().startsWith("/") ? u.getPath().substring(1) : u.getPath();
            if (!p.isEmpty() && !p.endsWith("/")) {
                p += "/";
            }
            return new S3Location(u.getHost(), p);
        }

        public S3Location child(String name) {
            return new S3Location(bucket, prefix + name + "/");
        }
    }

    /** Uploads every file under {@code localDir}, MANIFEST last. Returns bytes uploaded. */
    public long upload(Path localDir, S3Location dest) throws IOException {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(localDir)) {
            s.filter(Files::isRegularFile).forEach(files::add);
        }
        files.sort((a, b) -> {
            boolean ma = a.getFileName().toString().equals(IndexManifest.FILE);
            boolean mb = b.getFileName().toString().equals(IndexManifest.FILE);
            return ma == mb ? a.compareTo(b) : (ma ? 1 : -1);
        });
        long bytes = 0;
        for (Path f : files) {
            String key = dest.prefix() + localDir.relativize(f).toString().replace('\\', '/');
            s3.putObject(PutObjectRequest.builder().bucket(dest.bucket()).key(key).build(), RequestBody.fromFile(f));
            bytes += Files.size(f);
        }
        return bytes;
    }

    /**
     * Downloads an index directory into {@code localDir}, skipping files already present with the
     * same size (a restarted replica re-uses its cache). Returns bytes downloaded.
     */
    public long download(S3Location src, Path localDir) throws IOException {
        Files.createDirectories(localDir);
        List<S3Object> objects = new ArrayList<>();
        String token = null;
        do {
            ListObjectsV2Response r = s3.listObjectsV2(ListObjectsV2Request.builder()
                    .bucket(src.bucket()).prefix(src.prefix()).continuationToken(token).build());
            objects.addAll(r.contents());
            token = r.isTruncated() ? r.nextContinuationToken() : null;
        } while (token != null);
        if (objects.stream().noneMatch(o -> o.key().endsWith("/" + IndexManifest.FILE) || o.key().equals(src.prefix() + IndexManifest.FILE))) {
            throw new IOException("no " + IndexManifest.FILE + " under s3://" + src.bucket() + "/" + src.prefix()
                    + " (upload incomplete or wrong prefix)");
        }
        objects.sort((a, b) -> Boolean.compare(a.key().endsWith(IndexManifest.FILE), b.key().endsWith(IndexManifest.FILE)));
        long bytes = 0;
        for (S3Object o : objects) {
            String rel = o.key().substring(src.prefix().length());
            if (rel.isEmpty() || rel.endsWith("/")) {
                continue;
            }
            Path target = localDir.resolve(rel);
            if (Files.exists(target) && Files.size(target) == o.size() && !rel.equals(IndexManifest.FILE)) {
                continue;
            }
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(target.getFileName() + ".part");
            Files.deleteIfExists(tmp);
            s3.getObject(GetObjectRequest.builder().bucket(src.bucket()).key(o.key()).build(), tmp);
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            bytes += o.size();
        }
        return bytes;
    }

    @Override
    public void close() {
        s3.close();
    }

    /** CLI: {@code upload <local-index-root> s3://bucket/prefix} uploads every shard-N directory. */
    public static void main(String[] args) throws IOException {
        if (args.length != 3 || !args[0].equals("upload")) {
            System.err.println("usage: upload <local-index-root containing shard-N dirs> s3://bucket/prefix");
            System.exit(2);
        }
        Path root = Path.of(args[1]);
        S3Location dest = S3Location.parse(args[2]);
        try (S3SegmentStore store = new S3SegmentStore(); Stream<Path> dirs = Files.list(root)) {
            for (Path d : dirs.filter(p -> p.getFileName().toString().startsWith("shard-")).sorted().toList()) {
                long t0 = System.nanoTime();
                long b = store.upload(d, dest.child(d.getFileName().toString()));
                System.out.printf("uploaded %s: %,d bytes in %.1f s%n", d.getFileName(), b, (System.nanoTime() - t0) / 1e9);
            }
        }
    }
}
