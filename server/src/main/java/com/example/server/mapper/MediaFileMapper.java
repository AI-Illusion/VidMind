package com.example.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.server.entity.MediaFile;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MediaFileMapper extends BaseMapper<MediaFile> {
  @org.apache.ibatis.annotations.Select("SELECT subtitle_text FROM media_files WHERE id=#{id}")
  String subtitle(long id);
}
