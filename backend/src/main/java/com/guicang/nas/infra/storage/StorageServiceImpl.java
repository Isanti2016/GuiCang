package com.guicang.nas.infra.storage;

import com.guicang.nas.common.BizException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 存储访问服务实现（基于 java.nio.file，全部路径经 {@link PathUtils} 校验）。 */
@Service
public class StorageServiceImpl implements StorageService {

  private static final Logger log = LoggerFactory.getLogger(StorageServiceImpl.class);
  private static final String TMP_DIR = ".guicang-tmp";
  /** personal 根相对名。 */
  private static final String PERSONAL_ROOT = "personal";

  private final Path storageRoot;
  private final String nasGroup;
  private final boolean asUserEnabled;
  private final AsUserStorage asUserStorage;
  private GroupPrincipal nasGroupPrincipal;

  public StorageServiceImpl(
      @Value("${guicang.storage.root}") String storageRoot,
      @Value("${guicang.storage.nas-group:nasusers}") String nasGroup,
      AsUserStorage asUserStorage,
      @Value("${guicang.storage.asuser-enabled:false}") boolean asUserEnabled) {
    this.storageRoot = Path.of(storageRoot).toAbsolutePath().normalize();
    this.nasGroup = nasGroup;
    this.asUserStorage = asUserStorage;
    this.asUserEnabled = asUserEnabled;
  }

  /**
   * 目标相对路径是否应路由到 asuser，并返回其 personal 属主用户名。
   *
   * <p>仅当开关开启且路径严格位于 {@code personal/<owner>/}（含 owner 目录本身）时返回 owner；
   * {@code personal} 根本身不路由（容器由服务账号组权限遍历）。
   *
   * @param relativePath 存储根下相对路径
   * @return 属主用户名；不路由返回 null
   */
  String ownerOf(String relativePath) {
    if (!asUserEnabled) {
      return null;
    }
    String p = trimSlashes(relativePath);
    if (!p.startsWith(PERSONAL_ROOT + "/")) {
      return null;
    }
    String rest = p.substring((PERSONAL_ROOT + "/").length());
    if (rest.isEmpty()) {
      return null;
    }
    int slash = rest.indexOf('/');
    return slash < 0 ? rest : rest.substring(0, slash);
  }

  /** 去掉属主前缀后的路径（personal/&lt;owner&gt; 之下相对路径）。 */
  String ownerRel(String relativePath, String owner) {
    String p = trimSlashes(relativePath);
    String prefix = PERSONAL_ROOT + "/" + owner;
    String rest = p.startsWith(prefix) ? p.substring(prefix.length()) : p;
    while (rest.startsWith("/")) {
      rest = rest.substring(1);
    }
    return rest;
  }

  private static String trimSlashes(String path) {
    String t = path == null ? "" : path.replace('\\', '/').trim();
    while (t.startsWith("/")) {
      t = t.substring(1);
    }
    while (t.endsWith("/")) {
      t = t.substring(0, t.length() - 1);
    }
    return t;
  }

  /**
   * 目录列表（按名称排序，目录在前）。
   *
   * @param relativePath 存储根下相对路径
   * @return 目录下的文件条目列表
   */
  @Override
  public List<FileEntry> list(String relativePath) {
    String owner = ownerOf(relativePath);
    if (owner != null) {
      return asUserStorage.list(owner, ownerRel(relativePath, owner));
    }
    Path dir = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, dir);
    if (!Files.isDirectory(dir)) {
      throw new BizException("目录不存在: " + relativePath);
    }
    try (var stream = Files.list(dir)) {
      return stream
          .map(this::toEntry)
          .sorted(Comparator.comparing(FileEntry::dir).reversed().thenComparing(FileEntry::name))
          .toList();
    } catch (IOException e) {
      throw new BizException("读取目录失败: " + relativePath);
    }
  }

  /**
   * 新建目录（含多级）。
   *
   * @param relativePath 要创建的目录相对路径
   */
  @Override
  public void mkdir(String relativePath) {
    String owner = ownerOf(relativePath);
    if (owner != null) {
      asUserStorage.mkdir(owner, ownerRel(relativePath, owner));
      return;
    }
    Path target = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, target);
    if (Files.exists(target)) {
      throw new BizException("已存在同名目录/文件: " + relativePath);
    }
    try {
      Files.createDirectories(target);
      ensureGroupWritable(target);
    } catch (IOException e) {
      throw new BizException("创建目录失败: " + relativePath);
    }
  }

  /**
   * 重命名/移动目录项。
   *
   * @param relativePath 原相对路径
   * @param newName 新名称
   */
  @Override
  public void rename(String relativePath, String newName) {
    validateName(newName);
    String owner = ownerOf(relativePath);
    if (owner != null) {
      String rel = ownerRel(relativePath, owner);
      String targetRel = (rel.indexOf('/') < 0 ? "" : rel.substring(0, rel.lastIndexOf('/') + 1))
          + newName;
      asUserStorage.move(owner, rel, targetRel);
      return;
    }
    Path source = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, source);
    Path target = source.resolveSibling(newName);
    if (Files.exists(target)) {
      throw new BizException("目标已存在: " + newName);
    }
    try {
      Files.move(source, target);
      ensureGroupWritable(target);
    } catch (IOException e) {
      throw new BizException("重命名失败: " + relativePath);
    }
  }

  /**
   * 移动到目标路径。
   *
   * @param relativePath 源相对路径
   * @param targetPath 目标目录相对路径
   */
  @Override
  public void move(String relativePath, String targetPath) {
    String srcOwner = ownerOf(relativePath);
    String dstOwner = ownerOf(targetPath);
    if (srcOwner != null || dstOwner != null) {
      String destRel = trimSlashes(targetPath) + "/" + basename(relativePath);
      copyMove(relativePath, srcOwner, destRel, dstOwner);
      return;
    }
    Path source = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, source);
    Path target = PathUtils.resolve(storageRoot, targetPath);
    PathUtils.checkRealPath(storageRoot, target);
    if (!Files.isDirectory(target)) {
      throw new BizException("目标必须是目录: " + targetPath);
    }
    Path dest = target.resolve(source.getFileName());
    if (Files.exists(dest)) {
      throw new BizException("目标位置已存在同名项");
    }
    try {
      Files.move(source, dest, StandardCopyOption.ATOMIC_MOVE);
      ensureGroupWritable(dest);
    } catch (IOException e) {
      throw new BizException("移动失败: " + relativePath);
    }
  }

  /**
   * 移动到指定完整目标路径（同卷原子改名；用于回收站迁移/恢复）。
   *
   * @param sourceRelativePath 源相对路径
   * @param targetRelativePath 目标完整相对路径
   */
  @Override
  public void moveTo(String sourceRelativePath, String targetRelativePath) {
    String srcOwner = ownerOf(sourceRelativePath);
    String dstOwner = ownerOf(targetRelativePath);
    if (srcOwner != null || dstOwner != null) {
      copyMove(sourceRelativePath, srcOwner, trimSlashes(targetRelativePath), dstOwner);
      return;
    }
    Path source = PathUtils.resolve(storageRoot, sourceRelativePath);
    PathUtils.checkRealPath(storageRoot, source);
    Path target = PathUtils.resolve(storageRoot, targetRelativePath);
    PathUtils.checkRealPath(storageRoot, target);
    if (!Files.exists(source)) {
      throw new BizException("不存在: " + sourceRelativePath);
    }
    if (Files.exists(target)) {
      throw new BizException("目标已存在: " + targetRelativePath);
    }
    Path parent = target.getParent();
    if (parent != null && !Files.isDirectory(parent)) {
      try {
        Files.createDirectories(parent);
      } catch (IOException e) {
        throw new BizException("目标目录不可用: " + parent);
      }
    }
    try {
      Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
      ensureGroupWritable(target);
    } catch (IOException e) {
      throw new BizException("移动失败: " + sourceRelativePath);
    }
  }

  /**
   * 删除目录项（目录须为空或递归删除）。
   *
   * @param relativePath 相对路径
   * @param recursive 是否递归删除
   */
  @Override
  public void delete(String relativePath, boolean recursive) {
    String owner = ownerOf(relativePath);
    if (owner != null) {
      asUserStorage.delete(owner, ownerRel(relativePath, owner), recursive);
      return;
    }
    Path target = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, target);
    if (!Files.exists(target)) {
      throw new BizException("不存在: " + relativePath);
    }
    try {
      if (recursive) {
        try (var walk = Files.walk(target)) {
          walk.sorted(Comparator.reverseOrder()).forEach(p -> deleteQuietly(p));
        }
      } else {
        Files.delete(target);
      }
    } catch (IOException e) {
      throw new BizException("删除失败: " + relativePath);
    }
  }

  private void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException e) {
      // 单文件删除失败不中断整体递归（后续抛错由调用方感知）
    }
  }

  /**
   * 流式上传：先写同卷临时文件 {@code <root>/.guicang-tmp/<uuid>.part}，完成后原子改名到目标。
   *
   * @param targetRelativePath 目标文件相对路径（含文件名）
   * @param inputStream 内容流
   * @param size 内容字节数（用于校验与进度）
   */
  @Override
  public void upload(String targetRelativePath, InputStream inputStream, long size) {
    String owner = ownerOf(targetRelativePath);
    if (owner != null) {
      validateName(basename(targetRelativePath));
      asUserStorage.write(owner, ownerRel(targetRelativePath, owner), inputStream, size, false);
      return;
    }
    Path target = PathUtils.resolve(storageRoot, targetRelativePath);
    PathUtils.checkRealPath(storageRoot, target);
    validateName(target.getFileName().toString());
    if (Files.exists(target)) {
      throw new BizException("目标已存在: " + targetRelativePath);
    }
    Path tmpDir = storageRoot.resolve(TMP_DIR);
    try {
      Files.createDirectories(tmpDir);
      // 同卷临时文件，保证最终 rename 原子且不跨设备
      Path tmp = tmpDir.resolve(UUID.randomUUID() + ".part");
      try {
        copyStream(inputStream, tmp, size);
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        ensureGroupWritable(target);
      } finally {
        Files.deleteIfExists(tmp);
      }
    } catch (IOException e) {
      throw new BizException("上传写入失败: " + targetRelativePath);
    }
  }

  /**
   * 文本写入（md/txt 保存）：同卷临时文件 + 原子改名，允许覆盖已存在文件。
   *
   * @param relativePath 目标相对路径
   * @param content 文本内容
   */
  @Override
  public void writeText(String relativePath, String content) {
    String owner = ownerOf(relativePath);
    if (owner != null) {
      validateName(basename(relativePath));
      asUserStorage.write(
          owner,
          ownerRel(relativePath, owner),
          new java.io.ByteArrayInputStream(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
          content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
          true);
      return;
    }
    Path target = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, target);
    validateName(target.getFileName().toString());
    Path tmpDir = storageRoot.resolve(TMP_DIR);
    try {
      Files.createDirectories(tmpDir);
      Path tmp = tmpDir.resolve(UUID.randomUUID() + ".part");
      try {
        Files.writeString(tmp, content);
        Files.move(
            tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        ensureGroupWritable(target);
      } finally {
        Files.deleteIfExists(tmp);
      }
    } catch (IOException e) {
      throw new BizException("文本保存失败: " + relativePath);
    }
  }

  /**
   * 读取文本文件内容（超过 maxBytes 拒绝，防内存放大）。
   *
   * @param relativePath 文件相对路径
   * @param maxBytes 最大允许字节数
   * @return 文本内容
   */
  @Override
  public String readText(String relativePath, long maxBytes) {
    String owner = ownerOf(relativePath);
    if (owner != null) {
      return asUserStorage.readText(owner, ownerRel(relativePath, owner), maxBytes);
    }
    Path file = resolveFile(relativePath);
    try {
      long size = Files.size(file);
      if (size > maxBytes) {
        throw new BizException("文本文件过大（超过 " + (maxBytes / 1024 / 1024) + "MB），请用下载查看");
      }
      return Files.readString(file);
    } catch (IOException e) {
      throw new BizException("读取文本失败: " + relativePath);
    }
  }

  /**
   * 解析并校验文件相对路径，返回绝对路径（用于下载/预览流式读取）。
   *
   * @param relativePath 文件相对路径
   * @return 文件绝对路径
   */
  @Override
  public Path resolveFile(String relativePath) {
    Path file = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, file);
    if (!Files.isRegularFile(file)) {
      throw new BizException("文件不存在: " + relativePath);
    }
    return file;
  }

  /**
   * 解析并校验相对路径（文件或目录均可，需真实存在），返回绝对路径。
   *
   * @param relativePath 相对路径
   * @return 绝对路径
   */
  @Override
  public Path resolvePath(String relativePath) {
    Path file = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, file);
    if (!Files.exists(file)) {
      throw new BizException("不存在: " + relativePath);
    }
    return file;
  }

  /**
   * 解析并校验写目标相对路径（允许目标尚不存在，仅防越界），返回绝对路径。
   *
   * @param relativePath 写目标相对路径
   * @return 绝对路径
   */
  @Override
  public Path resolveForWrite(String relativePath) {
    Path file = PathUtils.resolve(storageRoot, relativePath);
    PathUtils.checkRealPath(storageRoot, file);
    return file;
  }

  /**
   * 存储根绝对路径。
   *
   * @return 存储根路径
   */
  @Override
  public Path root() {
    return storageRoot;
  }

  private void copyStream(InputStream inputStream, Path tmp, long expectedSize) throws IOException {
    try (OutputStream out = Files.newOutputStream(tmp)) {
      byte[] buffer = new byte[8192];
      long written = 0;
      int read;
      while ((read = inputStream.read(buffer)) != -1) {
        out.write(buffer, 0, read);
        written += read;
      }
      if (expectedSize >= 0 && written != expectedSize) {
        throw new IOException("文件大小与声明不符: expected=" + expectedSize + " actual=" + written);
      }
    }
  }

  private void validateName(String name) {
    if (name == null || name.isBlank() || name.contains("/") || name.contains("\\")) {
      throw new BizException("名称不合法");
    }
  }

  /** 跨存储机制移动（asuser ↔ NIO）：读源 → 写目标 → 删源。用于回收站/跨空间移动。 */
  private void copyMove(String srcRel, String srcOwner, String dstRel, String dstOwner) {
    try (InputStream in = openRead(srcRel, srcOwner)) {
      writeTo(dstRel, dstOwner, in);
    } catch (IOException e) {
      throw new BizException("移动失败（读写异常）: " + srcRel);
    }
    deleteFrom(srcRel, srcOwner);
  }

  private InputStream openRead(String rel, String owner) {
    if (owner != null) {
      return asUserStorage.read(owner, ownerRel(rel, owner), -1, -1);
    }
    try {
      return Files.newInputStream(resolveFile(rel));
    } catch (IOException e) {
      throw new BizException("读取失败: " + rel);
    }
  }

  private void writeTo(String rel, String owner, InputStream in) {
    if (owner != null) {
      asUserStorage.write(owner, ownerRel(rel, owner), in, -1, false);
      return;
    }
    Path target = PathUtils.resolve(storageRoot, rel);
    PathUtils.checkRealPath(storageRoot, target);
    Path tmpDir = storageRoot.resolve(TMP_DIR);
    try {
      Files.createDirectories(tmpDir);
      Path parent = target.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Path tmp = tmpDir.resolve(UUID.randomUUID() + ".part");
      try {
        copyStream(in, tmp, -1);
        if (Files.exists(target)) {
          throw new BizException("目标已存在: " + rel);
        }
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
      } finally {
        Files.deleteIfExists(tmp);
      }
    } catch (IOException e) {
      throw new BizException("写入失败: " + rel);
    }
  }

  private void deleteFrom(String rel, String owner) {
    if (owner != null) {
      asUserStorage.delete(owner, ownerRel(rel, owner), true);
      return;
    }
    try {
      Files.deleteIfExists(resolvePath(rel));
    } catch (IOException e) {
      throw new BizException("删除失败: " + rel);
    }
  }

  /** 路径最后一段（文件/目录名）。 */
  private static String basename(String relativePath) {
    String p = trimSlashes(relativePath);
    int slash = p.lastIndexOf('/');
    return slash < 0 ? p : p.substring(slash + 1);
  }

  @Override
  public String personalOwner(String relativePath) {
    return ownerOf(relativePath);
  }

  @Override
  public InputStream openPersonalRead(String relativePath) {
    String owner = ownerOf(relativePath);
    if (owner == null) {
      throw new BizException("非个人空间路径: " + relativePath);
    }
    return asUserStorage.read(owner, ownerRel(relativePath, owner), -1, -1);
  }

  @Override
  public PersonalFileStat personalStat(String relativePath) {
    String owner = ownerOf(relativePath);
    if (owner == null) {
      throw new BizException("非个人空间路径: " + relativePath);
    }
    return asUserStorage.stat(owner, ownerRel(relativePath, owner));
  }

  @Override
  public void put(String targetRelativePath, InputStream inputStream, long size) {
    String owner = ownerOf(targetRelativePath);
    if (owner != null) {
      validateName(basename(targetRelativePath));
      asUserStorage.write(owner, ownerRel(targetRelativePath, owner), inputStream, size, true);
      return;
    }
    Path target = PathUtils.resolve(storageRoot, targetRelativePath);
    PathUtils.checkRealPath(storageRoot, target);
    validateName(target.getFileName().toString());
    Path tmpDir = storageRoot.resolve(TMP_DIR);
    try {
      Files.createDirectories(tmpDir);
      Path tmp = tmpDir.resolve(UUID.randomUUID() + ".part");
      try {
        copyStream(inputStream, tmp, size);
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(tmp);
      }
    } catch (IOException e) {
      throw new BizException("写入失败: " + targetRelativePath);
    }
  }

  @Override
  public Path materializePersonal(String relativePath) {
    String owner = ownerOf(relativePath);
    if (owner == null) {
      throw new BizException("非个人空间路径: " + relativePath);
    }
    String name = basename(relativePath);
    int dot = name.lastIndexOf('.');
    String ext = dot < 0 ? "" : name.substring(dot);
    Path tmpDir = storageRoot.resolve(TMP_DIR);
    Path temp;
    try {
      Files.createDirectories(tmpDir);
      temp = tmpDir.resolve("personal-" + UUID.randomUUID() + ext);
      try (InputStream in = asUserStorage.read(owner, ownerRel(relativePath, owner), -1, -1);
          OutputStream out = Files.newOutputStream(temp)) {
        in.transferTo(out);
      }
      return temp;
    } catch (IOException e) {
      throw new BizException("读取个人空间文件失败: " + relativePath);
    }
  }

  private FileEntry toEntry(Path path) {
    try {
      boolean isDir = Files.isDirectory(path);
      long size = isDir ? 0 : Files.size(path);
      long mtime = Files.getLastModifiedTime(path).toMillis();
      String name = path.getFileName().toString();
      return new FileEntry(name, relativePathOf(path), isDir, size, mtime, classify(name, isDir));
    } catch (IOException e) {
      return new FileEntry(
          path.getFileName().toString(), relativePathOf(path), false, 0, 0, "other");
    }
  }

  private String relativePathOf(Path path) {
    return storageRoot.relativize(path).toString().replace('\\', '/');
  }

  /** 按扩展名归类：dir/image/video/note/other。 */
  static String classify(String name, boolean isDir) {
    if (isDir) {
      return "dir";
    }
    int dot = name.lastIndexOf('.');
    if (dot < 0) {
      return "other";
    }
    String ext = name.substring(dot + 1).toLowerCase();
    return switch (ext) {
      case "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg" -> "image";
      case "mp4", "mkv", "webm", "avi", "mov", "m4v" -> "video";
      case "md", "txt", "markdown" -> "note";
      default -> "other";
    };
  }

  /**
   * 个人空间写入后权限收口：目标位于 {@code personal/} 下时，设置组写权限（文件 0664 / 目录
   * 2770）并确保属组为 nas 组，保证 Samba/WebDAV 侧同一用户可读写（双向可用）。
   *
   * <p>仅当文件系统支持 POSIX 且 nas 组存在时生效；异常只告警不阻断业务（非 POSIX 或组缺失场景降级跳过）。
   *
   * @param target 已创建/移动完成的绝对路径
   */
  @Override
  public void ensureGroupWritable(Path target) {
    Path abs = target == null ? null : target.toAbsolutePath().normalize();
    if (abs == null || !isUnderPersonal(abs)) {
      return;
    }
    boolean isDir = Files.isDirectory(abs);
    try {
      Set<PosixFilePermission> perms =
          isDir
              ? PosixFilePermissions.fromString("rwxrwx---")
              : PosixFilePermissions.fromString("rw-rw-r--");
      Files.setPosixFilePermissions(abs, perms);
      GroupPrincipal group = nasGroupPrincipal();
      if (group != null) {
        PosixFileAttributeView view = Files.getFileAttributeView(abs, PosixFileAttributeView.class);
        if (view != null) {
          view.setGroup(group);
        }
      }
    } catch (IOException | UnsupportedOperationException e) {
      log.warn("个人空间文件权限收口跳过（目标 {}，原因 {}）", abs, e.getMessage());
    }
  }

  /** 目标绝对路径是否位于存储根 {@code personal/} 之下。 */
  private boolean isUnderPersonal(Path abs) {
    return abs.startsWith(storageRoot.resolve(PERSONAL_ROOT));
  }

  /** 解析并缓存 nas 组 principal；组不存在返回 null（降级跳过）。 */
  private GroupPrincipal nasGroupPrincipal() {
    if (nasGroupPrincipal != null || nasGroup == null || nasGroup.isBlank()) {
      return nasGroupPrincipal;
    }
    try {
      FileSystem fs = storageRoot.getFileSystem();
      UserPrincipal principal =
          fs.getUserPrincipalLookupService().lookupPrincipalByGroupName(nasGroup);
      nasGroupPrincipal = (GroupPrincipal) principal;
    } catch (IOException e) {
      log.warn("nas 组 {} 不存在，个人空间属组收口降级跳过", nasGroup);
    }
    return nasGroupPrincipal;
  }
}
