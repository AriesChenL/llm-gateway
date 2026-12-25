package com.lynn.gateway.billing;

import com.lynn.gateway.domain.RequestLog;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 结算记录的本地落盘（JSON Lines）：
 * <ul>
 *   <li>{@code pending-*.jsonl}：数据库不可用时整批暂存，恢复后重放并删除；</li>
 *   <li>{@code rejected.jsonl}：数据库正常但这条就是写不进去，带金额保留供人工补账。</li>
 * </ul>
 */
@Component
public class SettlementJournal {
    private static final String PENDING = "pending-";
    private static final String SUFFIX = ".jsonl";

    private final Path dir;
    private final JsonMapper json;

    public SettlementJournal(BillingProperties props, JsonMapper json) {
        this.dir = Path.of(props.journalDir());
        this.json = json;
    }

    public void savePending(List<RequestLog> logs) throws IOException {
        Files.createDirectories(dir);
        Path tmp = dir.resolve(UUID.randomUUID() + ".tmp");
        write(tmp, logs, false);
        // 先写完再改名，重放时不会读到半个文件；时间前缀保证按发生顺序重放
        Path target = dir.resolve(PENDING + System.currentTimeMillis() + "-" + UUID.randomUUID() + SUFFIX);
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
    }

    public void saveRejected(RequestLog log) throws IOException {
        Files.createDirectories(dir);
        write(dir.resolve("rejected" + SUFFIX), List.of(log), true);
    }

    public List<Path> pending() {
        if (!Files.isDirectory(dir)) return List.of();
        try (var files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().startsWith(PENDING)).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public List<RequestLog> read(Path file) throws IOException {
        return Files.readAllLines(file).stream().filter(l -> !l.isBlank())
                .map(l -> json.readValue(l, RequestLog.class)).toList();
    }

    /** 用 FileOutputStream 而不是 NIO 通道：后者在线程被中断时会直接关闭，停机时可能丢数据。 */
    private synchronized void write(Path file, List<RequestLog> logs, boolean append) throws IOException {
        String body = logs.stream().map(json::writeValueAsString).collect(Collectors.joining("\n", "", "\n"));
        try (FileOutputStream out = new FileOutputStream(file.toFile(), append)) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
    }
}
