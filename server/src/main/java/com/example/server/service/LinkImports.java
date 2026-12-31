package com.example.server.service;

import com.example.server.dto.MediaSummary;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class LinkImports {
  public record Status(String id, String state, MediaSummary media) {}

  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final MediaIngestService ingest;
  private final MediaService media;
  private final TaskExecutor pool;

  public LinkImports(
      JdbcTemplate db,
      TransactionTemplate tx,
      MediaIngestService ingest,
      MediaService media,
      @Qualifier("importExecutor") TaskExecutor pool) {
    this.db = db;
    this.tx = tx;
    this.ingest = ingest;
    this.media = media;
    this.pool = pool;
  }

  public Status start(String url, Long user) {
    if (url == null || url.isBlank() || url.length() > 4096)
      throw new IllegalArgumentException("请输入有效视频链接");
    String id = java.util.UUID.randomUUID().toString();
    db.update(
        "insert into link_imports(id,user_id,source_url,state,due) values(?,?,?,'QUEUED',now(3))",
        id,
        user,
        url);
    schedule(id);
    return new Status(id, "QUEUED", null);
  }

  @Scheduled(fixedDelay = 10000)
  public void recover() {
    db.update("delete from link_imports where state in ('COMPLETED','FAILED') and due<now(3)");
    db.update(
        "update link_imports set state='FAILED',source_url=null,due=now(3)+interval 2 hour where state='RUNNING' and attempt>=3 and due<=now(3)");
    for (String id :
        db.queryForList(
            "select id from link_imports where state in ('QUEUED','RUNNING') and due<=now(3) order by due limit 8",
            String.class)) schedule(id);
  }

  private void schedule(String id) {
    try {
      pool.execute(() -> execute(id));
    } catch (org.springframework.core.task.TaskRejectedException busy) {
      db.update(
          "update link_imports set due=now(3)+interval 15 second where id=? and state='QUEUED'",
          id);
    }
  }

  void execute(String id) {
    var row =
        tx.execute(
            status -> {
              if (db.update(
                      "update link_imports set state='RUNNING',attempt=attempt+1,due=now(3)+interval 40 minute where id=? and state in ('QUEUED','RUNNING') and attempt<3 and due<=now(3)",
                      id)
                  != 1) return null;
              return db.queryForMap(
                  "select source_url,user_id,attempt from link_imports where id=?", id);
            });
    if (row == null) return;
    int attempt = ((Number) row.get("attempt")).intValue();
    try {
      ingest.ingestUrl(
          (String) row.get("source_url"),
          ((Number) row.get("user_id")).longValue(),
          save ->
              tx.execute(
                  status -> {
                    var file = save.get();
                    if (db.update(
                            "update link_imports set state='COMPLETED',media_id=?,source_url=null,due=now(3)+interval 2 hour where id=? and state='RUNNING' and attempt=?",
                            file.getId(),
                            id,
                            attempt)
                        != 1) throw new IllegalStateException("导入已被接管");
                    return file;
                  }));
    } catch (Exception failure) {
      boolean terminal =
          attempt >= 3
              || failure instanceof IllegalArgumentException
              || failure instanceof SecurityException;
      db.update(
          "update link_imports set state=?,source_url=if(?,null,source_url),due=timestampadd(second,?,now(3)) where id=? and state='RUNNING' and attempt=?",
          terminal ? "FAILED" : "QUEUED",
          terminal,
          terminal ? 7200 : 15 << attempt,
          id,
          attempt);
      org.slf4j.LoggerFactory.getLogger(getClass())
          .warn(
              "link_import_failed job={} attempt={} type={}",
              id,
              attempt,
              failure.getClass().getSimpleName());
    }
  }

  public Status get(Long user, String id) {
    var rows =
        db.queryForList(
            "select state,media_id from link_imports where id=? and user_id=?", id, user);
    if (rows.isEmpty()) throw new java.util.NoSuchElementException("导入任务不存在或已过期");
    var row = rows.getFirst();
    Number file = (Number) row.get("media_id");
    return new Status(
        id,
        (String) row.get("state"),
        file == null
            ? null
            : MediaSummary.from(media.requireOwnedMetadata(file.longValue(), user)));
  }
}
