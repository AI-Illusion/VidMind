package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.utils.MinioUtils;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ChunkUploadService {

  private static final Logger log = LoggerFactory.getLogger(ChunkUploadService.class);
  private static final String UPLOAD_KEY_PREFIX = "upload:chunked:";
  private static final long MAX_CHUNK_BYTES = 5L * 1024 * 1024;

  @org.springframework.beans.factory.annotation.Value("${media.max-upload-bytes:10737418240}")
  private long maxBytes = 10737418240L;

  private static final String CHUNK_OBJECT_PREFIX = "chunk-uploads/";

  private final StringRedisTemplate redisTemplate;
  private final RedissonClient redissonClient;
  private final MinioUtils minioUtils;
  private final MediaService mediaService;
  private final UploadLedger ledger;
  private final com.example.server.utils.MediaProcessRunner processes;

  public ChunkUploadService(
      StringRedisTemplate redisTemplate,
      RedissonClient redissonClient,
      MinioUtils minioUtils,
      MediaService mediaService,
      UploadLedger ledger,
      com.example.server.utils.MediaProcessRunner processes) {
    this.ledger = ledger;
    this.processes = processes;
    this.redisTemplate = redisTemplate;
    this.redissonClient = redissonClient;
    this.minioUtils = minioUtils;
    this.mediaService = mediaService;
  }

  public String initialize(
      String filename, int totalChunks, Long userId, Long size, String fingerprint)
      throws IOException {
    String normalizedFilename = mediaService.normalizeVideoFilename(filename);
    if (totalChunks <= 0 || totalChunks > Math.ceilDiv(maxBytes, MAX_CHUNK_BYTES)) {
      throw new IllegalArgumentException(
          "totalChunks must be between 1 and " + Math.ceilDiv(maxBytes, MAX_CHUNK_BYTES));
    }
    if (userId == null) throw new SecurityException("missing authenticated user");

    String uploadId = UUID.randomUUID().toString();
    Map<String, String> metadata = new HashMap<>();
    if (size != null) {
      if (size < 1
          || size > maxBytes
          || (size + MAX_CHUNK_BYTES - 1) / MAX_CHUNK_BYTES != totalChunks
          || fingerprint == null
          || !fingerprint.matches("[a-f0-9]{64}"))
        throw new IllegalArgumentException("上传大小或内容指纹无效");
      metadata.put("size", size.toString());
      metadata.put("fingerprint", fingerprint);
    }
    ledger.begin(uploadId, userId, totalChunks, normalizedFilename, size, fingerprint);
    metadata.put("filename", normalizedFilename);
    metadata.put("totalChunks", String.valueOf(totalChunks));
    metadata.put("userId", String.valueOf(userId));
    cacheMetadata(uploadId, metadata);
    return uploadId;
  }

  public Set<Integer> uploadedChunks(String uploadId, Long userId) {
    requireUpload(uploadId, userId);
    return new TreeSet<>(ledger.parts(uploadId).keySet());
  }

  private void cacheMetadata(String id, Map<?, ?> metadata) {
    try {
      redisTemplate.opsForHash().putAll(uploadKey(id), metadata);
      redisTemplate.expire(uploadKey(id), 1, TimeUnit.DAYS);
    } catch (RuntimeException e) {
      log.warn("upload_metadata_cache_failed id={}", id, e);
    }
  }

  public void uploadChunk(
      String uploadId, int chunkIndex, int totalChunks, MultipartFile chunk, Long userId)
      throws Exception {
    if (chunk == null || chunk.isEmpty()) throw new IllegalArgumentException("chunk is empty");
    if (chunk.getSize() > MAX_CHUNK_BYTES) {
      throw new IllegalArgumentException("chunk size cannot exceed 5MB");
    }

    Map<Object, Object> metadata = requireUpload(uploadId, userId);
    int expectedChunks = Integer.parseInt(String.valueOf(metadata.get("totalChunks")));
    if (totalChunks != expectedChunks || chunkIndex < 0 || chunkIndex >= expectedChunks) {
      throw new IllegalArgumentException("invalid chunk index or totalChunks");
    }
    // A response can be lost after merging. Late chunk retries must not recreate
    // temporary objects for an upload that already has its final media record.
    if (completedUpload(uploadId, userId) != null) return;

    RLock uploadLock = redissonClient.getReadWriteLock("lock:upload:state:" + uploadId).readLock();
    boolean acquired = false;
    try {
      acquired = uploadLock.tryLock(30, TimeUnit.SECONDS);
      if (!acquired) throw new BusinessException(ErrorCode.CONFLICT, "该上传任务正在合并中，请稍后重试");
      // Completion may have won while this request waited for the shared state lock.
      if (completedUpload(uploadId, userId) != null) return;
      metadata = requireUpload(uploadId, userId);
      if (metadata.containsKey("size")) {
        long expected =
            Math.min(
                MAX_CHUNK_BYTES,
                Long.parseLong(metadata.get("size").toString()) - MAX_CHUNK_BYTES * chunkIndex);
        if (chunk.getSize() != expected) throw new IllegalArgumentException("分片长度不符");
      }
      String digest =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(chunk.getBytes()));
      if (ledger.alreadyStored(uploadId, chunkIndex, digest)) return;
      try (InputStream inputStream = chunk.getInputStream()) {
        minioUtils.uploadObject(
            chunkObjectName(uploadId, chunkIndex),
            inputStream,
            chunk.getSize(),
            "application/octet-stream");
      }
      ledger.markReady(uploadId, chunkIndex);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } finally {
      if (acquired && uploadLock.isHeldByCurrentThread()) uploadLock.unlock();
    }
  }

  public MediaFile complete(String uploadId, Long userId) throws Exception {
    return complete(uploadId, userId, null);
  }

  public MediaFile complete(String uploadId, Long userId, String subtitle) throws Exception {
    validateUploadId(uploadId);
    RLock mergeLock = redissonClient.getReadWriteLock("lock:upload:state:" + uploadId).writeLock();
    // 这两种情况是客户端可重试的“状态冲突”，不是服务端故障：用 BusinessException 标成 409，
    // 避免和本类中真正的内部错误（如 sha256Digest 的 IllegalStateException）混在一起被兜底成 500。
    if (!mergeLock.tryLock()) {
      throw new BusinessException(ErrorCode.CONFLICT, "该上传任务正在合并中，请稍后重试");
    }

    try {
      MediaFile completed = completedUpload(uploadId, userId);
      if (completed != null) return completed;

      Map<Object, Object> metadata = requireUpload(uploadId, userId);
      String filename = String.valueOf(metadata.get("filename"));
      int totalChunks = Integer.parseInt(String.valueOf(metadata.get("totalChunks")));
      var parts = ledger.parts(uploadId);
      Set<Integer> uploadedChunks = parts.keySet();
      if (uploadedChunks.size() != totalChunks) {
        throw new BusinessException(
            ErrorCode.CONFLICT, "分片尚未全部上传完成（已传 " + uploadedChunks.size() + "/" + totalChunks + "）");
      }

      Path mergedFile = Files.createTempFile("vidmind-merged-", fileSuffix(filename));
      MessageDigest digest = sha256Digest();
      MessageDigest manifest = MessageDigest.getInstance("SHA-256");
      try {
        long required =
            metadata.containsKey("size")
                ? Long.parseLong(metadata.get("size").toString())
                : totalChunks * MAX_CHUNK_BYTES;
        if (Files.getFileStore(mergedFile).getUsableSpace() < required + (512L << 20))
          throw new IOException("临时磁盘空间不足");
        try (OutputStream fileOutput = Files.newOutputStream(mergedFile);
            DigestOutputStream digestOutput = new DigestOutputStream(fileOutput, digest);
            BufferedOutputStream output = new BufferedOutputStream(digestOutput)) {
          for (int i = 0; i < totalChunks; i++) {
            var part = MessageDigest.getInstance("SHA-256");
            minioUtils.copyObjectTo(
                chunkObjectName(uploadId, i), new DigestOutputStream(output, part));
            byte[] bytes = part.digest();
            if (!HexFormat.of().formatHex(bytes).equals(parts.get(i)))
              throw new BusinessException(ErrorCode.CONFLICT, "分片校验失败，请重建上传");
            manifest.update(bytes);
          }
        }

        if (Files.size(mergedFile) > maxBytes
            || metadata.containsKey("size")
                && (Files.size(mergedFile) != Long.parseLong(metadata.get("size").toString())
                    || !HexFormat.of()
                        .formatHex(manifest.digest())
                        .equals(metadata.get("fingerprint"))))
          throw new BusinessException(ErrorCode.CONFLICT, "文件校验不一致，请重新上传");
        processes.probe(mergedFile.toString());
        String fileUrl = minioUtils.uploadLocalFile(mergedFile.toFile(), filename);
        MediaFile mediaFile =
            ledger.finish(
                uploadId,
                totalChunks,
                filename,
                fileUrl,
                userId,
                HexFormat.of().formatHex(digest.digest()),
                subtitle);
        try {
          redisTemplate
              .opsForValue()
              .set(completedKey(uploadId), String.valueOf(mediaFile.getId()), 25, TimeUnit.HOURS);
          redisTemplate.expire(uploadKey(uploadId), 1, TimeUnit.DAYS);
        } catch (RuntimeException error) {
          log.warn("upload_receipt_cache_unavailable id={}", uploadId, error);
        }
        return mediaFile;
      } finally {
        Files.deleteIfExists(mergedFile);
      }
    } finally {
      if (mergeLock.isHeldByCurrentThread()) mergeLock.unlock();
    }
  }

  private MediaFile completedUpload(String uploadId, Long userId) {
    Long id = ledger.completed(uploadId, userId);
    if (id == null) {
      String cached = redisTemplate.opsForValue().get(completedKey(uploadId));
      if (cached == null) return null;
      try {
        id = Long.valueOf(cached);
      } catch (NumberFormatException e) {
        redisTemplate.delete(completedKey(uploadId));
        return null;
      }
    }
    try {
      return mediaService.requireOwnedMedia(id, userId);
    } catch (java.util.NoSuchElementException e) {
      throw new BusinessException(ErrorCode.UPLOAD_EXPIRED, "原文件已删除，请重新选择");
    }
  }

  public void abandon(String uploadId, Long user) {
    validateUploadId(uploadId);
    var lock = redissonClient.getReadWriteLock("lock:upload:state:" + uploadId).writeLock();
    if (!lock.tryLock()) throw new BusinessException(ErrorCode.CONFLICT, "上传正在进行");
    try {
      requireUpload(uploadId, user);
      redisTemplate.delete(uploadKey(uploadId));
      ledger.abandon(uploadId, user);
    } finally {
      lock.unlock();
    }
  }

  public void verifyFile(String id, Long user, String fingerprint) {
    if (fingerprint == null) return;
    if (!fingerprint.equals(requireUpload(id, user).get("fingerprint")))
      throw new BusinessException(ErrorCode.UPLOAD_EXPIRED, "无法确认文件一致，请重新上传");
    completedUpload(id, user);
  }

  private Map<Object, Object> requireUpload(String uploadId, Long userId) {
    validateUploadId(uploadId);
    Map<Object, Object> metadata = redisTemplate.opsForHash().entries(uploadKey(uploadId));
    if (metadata.isEmpty()) {
      metadata = ledger.metadata(uploadId);
      if (!metadata.isEmpty()) cacheMetadata(uploadId, metadata);
    }
    if (metadata.isEmpty()) {
      throw new BusinessException(ErrorCode.UPLOAD_EXPIRED, "上传已过期");
    }
    if (!Objects.equals(String.valueOf(userId), String.valueOf(metadata.get("userId")))) {
      throw new SecurityException("无权访问该上传任务");
    }
    return metadata;
  }

  private void validateUploadId(String uploadId) {
    try {
      UUID.fromString(uploadId);
    } catch (Exception e) {
      throw new IllegalArgumentException("invalid uploadId");
    }
  }

  private MessageDigest sha256Digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  private String uploadKey(String uploadId) {
    return UPLOAD_KEY_PREFIX + uploadId;
  }

  private String completedKey(String uploadId) {
    return uploadKey(uploadId) + ":completed";
  }

  private String chunkObjectName(String uploadId, int chunkIndex) {
    validateUploadId(uploadId);
    return CHUNK_OBJECT_PREFIX + uploadId + "/part-" + chunkIndex;
  }

  private String fileSuffix(String filename) {
    int dot = filename.lastIndexOf('.');
    return dot >= 0 ? filename.substring(dot) : "";
  }
}
