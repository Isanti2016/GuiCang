package com.guicang.nas.module.file.dto;

import java.io.InputStream;
import java.nio.file.Path;

/**
 * 文件流信息（下载/预览用）。
 *
 * @param path 已校验的文件绝对路径（input 为空时使用）
 * @param size 文件大小（字节）
 * @param contentType MIME 类型
 * @param name 文件名
 * @param input 个人空间 asuser 流式读的输入流（path 为 null 时使用）；null 表示走本地 path
 */
public record FileStreamInfo(
    Path path, long size, String contentType, String name, InputStream input) {

  /** 兼容本地文件场景：input 为空。 */
  public FileStreamInfo(Path path, long size, String contentType, String name) {
    this(path, size, contentType, name, null);
  }
}
