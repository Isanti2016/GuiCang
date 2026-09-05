package com.guicang.nas.infra.storage;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;

/** 存储访问服务：目录/文件系统操作（全部经路径规范化与越权校验）。 */
public interface StorageService {

  /** 目录列表（按名称排序，目录在前）。 */
  List<FileEntry> list(String relativePath);

  /** 新建目录（含多级）。 */
  void mkdir(String relativePath);

  /** 重命名/移动目录项。 */
  void rename(String relativePath, String newName);

  /** 移动到目标路径。 */
  void move(String relativePath, String targetPath);

  /** 移动到指定完整目标路径（同卷原子改名；用于回收站迁移/恢复）。 */
  void moveTo(String sourceRelativePath, String targetRelativePath);

  /** 删除目录项（目录须为空或递归删除）。 */
  void delete(String relativePath, boolean recursive);

  /**
   * 流式上传：先写同卷临时文件 {@code <root>/.guicang-tmp/<uuid>.part}，完成后原子改名到目标。
   *
   * @param targetRelativePath 目标文件相对路径（含文件名）
   * @param inputStream 内容流
   * @param size 内容字节数（用于校验与进度）
   */
  void upload(String targetRelativePath, InputStream inputStream, long size);

  /**
   * 文本写入（md/txt 保存）：同卷临时文件 + 原子改名，允许覆盖已存在文件。
   *
   * @param relativePath 目标相对路径
   * @param content 文本内容
   */
  void writeText(String relativePath, String content);

  /** 读取文本文件内容（超过 maxBytes 拒绝，防内存放大）。 */
  String readText(String relativePath, long maxBytes);

  /** 解析并校验文件相对路径，返回绝对路径（用于下载/预览流式读取）。 */
  Path resolveFile(String relativePath);

  /** 解析并校验相对路径（文件或目录均可，需真实存在），返回绝对路径（用于 WebDAV PROPFIND 等）。 */
  Path resolvePath(String relativePath);

  /** 解析并校验写目标相对路径（允许目标尚不存在，仅防越界），返回绝对路径（用于 WebDAV PUT 等）。 */
  Path resolveForWrite(String relativePath);

  /** 存储根绝对路径。 */
  Path root();

  /**
   * 个人空间写入后权限收口：当目标位于 {@code personal/} 下时，设置组写权限（文件 0664 / 目录
   * 2770）并确保属组为 nas 组，保证 Samba/WebDAV 侧同一用户可读写（双向可用）。
   *
   * @param target 已创建/移动完成的绝对路径
   */
  void ensureGroupWritable(Path target);

  /**
   * 路径的 personal 属主（仅当 asuser 路由开启且路径位于 {@code personal/<owner>/} 时返回 owner）。
   *
   * @param relativePath 存储根下相对路径
   * @return 属主用户名；不路由返回 null
   */
  String personalOwner(String relativePath);

  /**
   * 以属主身份流式读取 personal 文件（helper asuser read；返回进程 stdout 流，调用方负责关闭）。
   *
   * @param relativePath 文件相对路径（须为 personal 路径且开关开启）
   * @return 文件内容流
   */
  InputStream openPersonalRead(String relativePath);

  /**
   * 以属主身份读取 personal 文件大小与修改时间。
   *
   * @param relativePath 文件相对路径（须为 personal 路径且开关开启）
   * @return 大小与修改时间
   */
  PersonalFileStat personalStat(String relativePath);

  /**
   * 覆盖写入（WebDAV PUT 语义）：personal 路径走 asuser，否则 NIO（同卷 tmp + 原子改名）。
   *
   * @param targetRelativePath 目标文件相对路径（含文件名）
   * @param inputStream 内容流
   * @param size 内容字节数（&lt;0 不校验）
   */
  void put(String targetRelativePath, InputStream inputStream, long size);

  /**
   * 将 personal 文件物化到后端可读的临时文件（用于缩略图/ffprobe 等需本地 Path 的消费方）。
   *
   * @param relativePath 文件相对路径（须为 personal 路径且开关开启）
   * @return 临时文件绝对路径（位于 {@code <root>/.guicang-tmp}）
   */
  Path materializePersonal(String relativePath);
}
