package com.example.server.service;

import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class MediaCleanup {
  private final JdbcTemplate db;
  private final MinioUtils objects;
  private final QdrantVectorStore vectors;
  private final ObjectMapper json;

  public MediaCleanup(
      JdbcTemplate db, MinioUtils objects, QdrantVectorStore vectors, ObjectMapper json) {
    this.db = db;
    this.objects = objects;
    this.vectors = vectors;
    this.json = json;
  }

  // Serialize acquisition and last-reference removal on the same SHA-256 row.
  String acquire(String hash, String uploaded) {
    db.update(
        "insert into media_assets(sha256,file_path,ref_count) values(?,?,1) on duplicate key update ref_count=ref_count+1",
        hash,
        uploaded);
    return db.queryForObject(
        "select file_path from media_assets where sha256=? for update", String.class, hash);
  }

  String release(String hash, String source) {
    if (hash == null || hash.length() != 64) return source;
    if (db.update(
            "update media_assets set ref_count=ref_count-1 where sha256=? and file_path=? and ref_count>0",
            hash,
            source)
        != 1) return null;
    return db.update("delete from media_assets where sha256=? and ref_count=0", hash) == 1
        ? source
        : null;
  }

  public void enqueue(Long id, String source, com.example.server.dto.VideoContext context) {
    var paths = new java.util.LinkedHashSet<String>();
    if (source != null && source.startsWith("http")) paths.add(source);
    if (context != null)
      context.segments().stream()
          .flatMap(s -> s.evidenceFrames().stream())
          .map(com.example.server.dto.VideoContext::frameObject)
          .filter(f -> objects.isManagedFile(f, "evidence-frames"))
          .forEach(paths::add);
    try {
      db.update(
          "INSERT INTO media_cleanup(media_id,paths) VALUES(?,?)",
          id,
          json.writeValueAsString(paths));
      db.update("DELETE FROM document_versions WHERE media_id=?", id);
      db.update("DELETE FROM agent_checkpoints WHERE media_id=?", id);
      db.update("DELETE FROM transcription_jobs WHERE media_id=?", id);
      db.update("DELETE FROM failed_analysis_tasks WHERE media_id=?", id);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  @Scheduled(fixedDelay = 30000)
  public void retry() {
    for (Long id :
        db.queryForList(
            "SELECT media_id FROM media_cleanup WHERE next_attempt<=NOW(3) ORDER BY next_attempt LIMIT 20",
            Long.class)) {
      if (db.update(
              "UPDATE media_cleanup SET attempts=attempts+1,next_attempt=NOW(3)+INTERVAL 5 MINUTE WHERE media_id=? AND next_attempt<=NOW(3)",
              id)
          != 1) continue;
      try {
        String paths =
            db.queryForObject("SELECT paths FROM media_cleanup WHERE media_id=?", String.class, id);
        for (String path : json.readValue(paths, String[].class)) objects.removeFile(path);
        objects.removeByPrefix("evidence-frames/guide-" + id + "-");
        vectors.deleteMedia(id);
        db.update("DELETE FROM media_cleanup WHERE media_id=?", id);
      } catch (Exception e) {
        org.slf4j.LoggerFactory.getLogger(getClass())
            .warn("media_cleanup_deferred mediaId={}", id, e);
      }
    }
  }
}
