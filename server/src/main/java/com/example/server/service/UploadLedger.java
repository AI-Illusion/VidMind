package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.utils.MinioUtils;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UploadLedger {
  private final JdbcTemplate db;
  private final MediaService media;
  private final RedissonClient locks;
  private final MinioUtils objects;
  private final StringRedisTemplate redis;

  public UploadLedger(
      JdbcTemplate db,
      MediaService media,
      RedissonClient locks,
      MinioUtils objects,
      StringRedisTemplate redis) {
    this.db = db;
    this.media = media;
    this.locks = locks;
    this.objects = objects;
    this.redis = redis;
  }

  public void begin(String id, Long user, int count, String name, Long size, String fingerprint) {
    db.update(
        "insert into media_uploads(upload_id,user_id,part_count,filename,byte_size,manifest_sha,cleanup_at) values(?,?,?,?,?,?,now()+interval 25 hour)",
        id,
        user,
        count,
        name,
        size,
        fingerprint);
  }

  public java.util.Map<Object, Object> metadata(String id) {
    return db.query(
        "select user_id,part_count,filename,byte_size,manifest_sha from media_uploads where upload_id=? and abandoned=false and filename is not null and (media_id is not null or cleanup_at>now())",
        rs -> {
          java.util.Map<Object, Object> fields = new java.util.HashMap<>();
          if (rs.next()) {
            fields.put("userId", rs.getString(1));
            fields.put("totalChunks", rs.getString(2));
            fields.put("filename", rs.getString(3));
            if (rs.getString(4) != null) {
              fields.put("size", rs.getString(4));
              fields.put("fingerprint", rs.getString(5));
            }
          }
          return fields;
        },
        id);
  }

  // Reserve the digest before the object write. A crashed writer may retry the same bytes.
  @Transactional
  public boolean alreadyStored(String id, int index, String digest) {
    db.update(
        "insert into upload_parts(upload_id,part_index,sha256) values(?,?,?) on duplicate key update ready=ready",
        id,
        index,
        digest);
    var row =
        db.queryForMap(
            "select sha256,ready+0 as done from upload_parts where upload_id=? and part_index=? for update",
            id,
            index);
    if (!digest.equals(row.get("sha256")))
      throw new com.example.server.exception.BusinessException(
          com.example.server.common.ErrorCode.CONFLICT, "分片内容冲突，请重建上传");
    return ((Number) row.get("done")).intValue() == 1;
  }

  @Transactional
  public void markReady(String id, int index) {
    db.update("update upload_parts set ready=true where upload_id=? and part_index=?", id, index);
    db.update(
        "update media_uploads set cleanup_at=now()+interval 25 hour where upload_id=? and media_id is null and abandoned=false",
        id);
  }

  public java.util.Map<Integer, String> parts(String id) {
    return db.query(
        "select part_index,sha256 from upload_parts where upload_id=? and ready=true",
        rs -> {
          var parts = new java.util.TreeMap<Integer, String>();
          while (rs.next()) parts.put(rs.getInt(1), rs.getString(2));
          return parts;
        },
        id);
  }

  public Long completed(String id, Long user) {
    return db.query(
        "select media_id from media_uploads where upload_id=? and user_id=? and media_id is not null",
        rs -> rs.next() ? rs.getLong(1) : null,
        id,
        user);
  }

  @Transactional
  public MediaFile finish(
      String id, int count, String filename, String url, Long user, String hash, String subtitle) {
    // Older sessions may predate the durable ledger. The primary key still fences concurrent
    // commits.
    db.update(
        "insert into media_uploads(upload_id,user_id,part_count) values(?,?,?) on duplicate key update upload_id=upload_id",
        id,
        user,
        count);
    MediaFile result = media.saveUploadedMedia(filename, url, user, hash, subtitle);
    if (db.update(
            "update media_uploads set media_id=?,cleanup_at=now() where upload_id=? and user_id=? and media_id is null",
            result.getId(),
            id,
            user)
        != 1) throw new IllegalStateException("上传会话已完成");
    return result;
  }

  public void abandon(String id, Long user) {
    db.update(
        "update media_uploads set abandoned=true,cleanup_at=now() where upload_id=? and user_id=? and media_id is null",
        id,
        user);
  }

  @Scheduled(fixedDelay = 30000)
  public void cleanExpired() {
    for (String id :
        db.queryForList(
            "select upload_id from media_uploads where cleanup_at<=now() order by cleanup_at limit 10",
            String.class)) {
      var lock = locks.getReadWriteLock("lock:upload:state:" + id).writeLock();
      if (!lock.tryLock()) continue;
      try {
        var row =
            db.queryForMap(
                "select media_id,part_count,filename,abandoned+0 as cancelled from media_uploads where cleanup_at<=now() and upload_id=?",
                id);
        boolean completed = row.get("media_id") != null;
        if (!completed
            && row.get("filename") == null
            && ((Number) row.get("cancelled")).intValue() == 0
            && Boolean.TRUE.equals(redis.hasKey("upload:chunked:" + id))) {
          db.update(
              "update media_uploads set cleanup_at=now()+interval 1 hour where upload_id=?", id);
          continue;
        }
        for (int i = 0; i < ((Number) row.get("part_count")).intValue(); i++)
          objects.removeObject("chunk-uploads/" + id + "/part-" + i);
        if (completed) db.update("update media_uploads set cleanup_at=null where upload_id=?", id);
        else db.update("delete from media_uploads where upload_id=? and media_id is null", id);
      } catch (org.springframework.dao.EmptyResultDataAccessException renewed) {
        continue;
      } catch (RuntimeException ex) {
        db.update(
            "update media_uploads set cleanup_at=now()+interval 10 minute where upload_id=?", id);
        org.slf4j.LoggerFactory.getLogger(getClass()).warn("upload_cleanup_deferred id={}", id, ex);
      } finally {
        lock.unlock();
      }
    }
  }
}
