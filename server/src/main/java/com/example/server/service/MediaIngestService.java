package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.YtDlpUtils;
import java.io.File;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class MediaIngestService {

  @org.springframework.beans.factory.annotation.Value("${media.max-upload-bytes:10737418240}")
  private long maxBytes = 10737418240L;

  private static final Logger log = LoggerFactory.getLogger(MediaIngestService.class);

  private final MinioUtils minioUtils;
  private final YtDlpUtils ytDlpUtils;
  private final MediaService mediaService;
  private final com.example.server.utils.MediaProcessRunner processes;

  public MediaIngestService(
      MinioUtils minioUtils,
      YtDlpUtils ytDlpUtils,
      MediaService mediaService,
      com.example.server.utils.MediaProcessRunner processes) {
    this.processes = processes;
    this.minioUtils = minioUtils;
    this.ytDlpUtils = ytDlpUtils;
    this.mediaService = mediaService;
  }

  public MediaFile ingestFile(MultipartFile file, Long userId, String subtitle) throws Exception {
    if (file == null || file.isEmpty()) throw new IllegalArgumentException("上传文件不能为空");

    String filename = mediaService.normalizeVideoFilename(file.getOriginalFilename());
    var temp =
        java.nio.file.Files.createTempFile(
            "media-direct-", filename.substring(filename.lastIndexOf('.')));
    try {
      file.transferTo(temp);
      processes.probe(temp.toString());
      String hash = mediaService.calculateSha256(temp.toFile());
      return mediaService.saveUploadedMedia(
          filename, minioUtils.uploadLocalFile(temp.toFile(), filename), userId, hash, subtitle);
    } finally {
      java.nio.file.Files.deleteIfExists(temp);
    }
  }

  public MediaFile ingestUrl(String url, Long userId) throws Exception {
    if (url == null || url.isBlank()) throw new IllegalArgumentException("视频链接不能为空");

    return ingestUrl(url, userId, java.util.function.Supplier::get);
  }

  MediaFile ingestUrl(
      String url,
      Long userId,
      java.util.function.Function<java.util.function.Supplier<MediaFile>, MediaFile> commit)
      throws Exception {
    File tempFile = null;
    try {
      tempFile = ytDlpUtils.downloadVideo(url);
      if (tempFile.length() > maxBytes) throw new IllegalArgumentException("视频超过允许的文件大小");
      processes.probe(tempFile.toString(), true);
      String hash = mediaService.calculateSha256(tempFile);
      String fileUrl = minioUtils.uploadLocalFile(tempFile);
      String filename = "WEB_" + tempFile.getName();
      return commit.apply(() -> mediaService.saveUploadedMedia(filename, fileUrl, userId, hash));
    } finally {
      // 这份文件只是搬运工，进了 MinIO 就别继续占着本地磁盘了。
      if (tempFile != null && tempFile.exists() && !tempFile.delete()) {
        log.warn("temporary_video_cleanup_failed path={}", tempFile.getAbsolutePath());
      }
    }
  }
}
