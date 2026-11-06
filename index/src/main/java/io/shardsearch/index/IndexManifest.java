package io.shardsearch.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * The commit point of an index directory: which segments are live, plus index-level metadata
 * (analyzer, shard id). Written to a temp file and atomically renamed, so a reader sees either
 * the old or the new set of segments, never a mix. Plain text with a CRC32 trailer.
 *
 * <pre>
 *   format=1
 *   analyzer=english-v1
 *   shard=0
 *   shards=4
 *   docs=71712
 *   segments=_0,_5,_9
 *   crc32=1234567
 * </pre>
 */
public record IndexManifest(String analyzerId, int shard, int shards, long docs, List<String> segments) {

    public static final String FILE = "MANIFEST";
    public static final int FORMAT = 1;

    public void write(Path dir) throws IOException {
        Map<String, String> kv = new LinkedHashMap<>();
        kv.put("format", Integer.toString(FORMAT));
        kv.put("analyzer", analyzerId);
        kv.put("shard", Integer.toString(shard));
        kv.put("shards", Integer.toString(shards));
        kv.put("docs", Long.toString(docs));
        kv.put("segments", String.join(",", segments));
        StringBuilder body = new StringBuilder();
        kv.forEach((k, v) -> body.append(k).append('=').append(v).append('\n'));
        CRC32 crc = new CRC32();
        crc.update(body.toString().getBytes(StandardCharsets.UTF_8));
        body.append("crc32=").append(crc.getValue()).append('\n');
        Path tmp = dir.resolve(FILE + ".tmp");
        Files.writeString(tmp, body.toString());
        Files.move(tmp, dir.resolve(FILE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public static boolean exists(Path dir) {
        return Files.exists(dir.resolve(FILE));
    }

    public static IndexManifest read(Path dir) throws IOException {
        List<String> lines = Files.readAllLines(dir.resolve(FILE));
        Map<String, String> kv = new LinkedHashMap<>();
        StringBuilder body = new StringBuilder();
        String crcLine = null;
        for (String line : lines) {
            if (line.startsWith("crc32=")) {
                crcLine = line.substring(6);
                break;
            }
            body.append(line).append('\n');
            int eq = line.indexOf('=');
            if (eq > 0) {
                kv.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        CRC32 crc = new CRC32();
        crc.update(body.toString().getBytes(StandardCharsets.UTF_8));
        if (crcLine == null || Long.parseLong(crcLine) != crc.getValue()) {
            throw new DiskSegment.CorruptIndexException("manifest checksum mismatch in " + dir);
        }
        int format = Integer.parseInt(kv.getOrDefault("format", "0"));
        if (format != FORMAT) {
            throw new DiskSegment.CorruptIndexException("unsupported manifest format " + format);
        }
        String segs = kv.getOrDefault("segments", "");
        List<String> segments = segs.isEmpty() ? List.of() : List.of(segs.split(","));
        return new IndexManifest(kv.get("analyzer"), Integer.parseInt(kv.getOrDefault("shard", "0")),
                Integer.parseInt(kv.getOrDefault("shards", "1")), Long.parseLong(kv.getOrDefault("docs", "0")),
                new ArrayList<>(segments));
    }
}
