package com.guicang.nas.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 个人空间权限收口测试：personal/ 下写入的文件/目录获得组写权限（文件 0664 / 目录 2770）， 保证 Samba/WebDAV 侧同一用户可读写；personal/
 * 之外不改变权限。
 */
class StoragePermsTest {

  @TempDir Path tempRoot;

  private StorageServiceImpl storageService;

  @BeforeEach
  void setUp() throws Exception {
    // asuser 路由开关关闭：本测试仅验证 NIO 路径的组写权限收口
    storageService =
        new StorageServiceImpl(
            tempRoot.toString(), "nasusers", new AsUserStorage("", "", false), false);
    // 跳过不支持 POSIX 权限的文件系统（如部分 CI 环境）
    Assumptions.assumeTrue(
        Files.getFileStore(tempRoot).supportsFileAttributeView("posix"), "文件系统不支持 POSIX 权限，跳过");
  }

  @Test
  void personal下上传文件获得组写权限() throws Exception {
    Files.createDirectories(tempRoot.resolve("personal/alice"));
    storageService.upload(
        "personal/alice/photo.jpg",
        new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)),
        4);

    Path file = tempRoot.resolve("personal/alice/photo.jpg");
    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
    assertThat(perms).contains(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_READ);
    assertThat(perms).doesNotContain(PosixFilePermission.OTHERS_WRITE);
  }

  @Test
  void personal下新建目录获得组写权限() throws Exception {
    storageService.mkdir("personal/alice/docs");

    Path dir = tempRoot.resolve("personal/alice/docs");
    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(dir);
    assertThat(perms).contains(PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE);
  }

  @Test
  void personal之外上传文件不改写权限() throws Exception {
    // 显式构造受控权限，验证 ensureGroupWritable 仅作用于 personal/ 下
    Path shared = tempRoot.resolve("shared");
    Files.createDirectories(shared);
    Path file = shared.resolve("photo.jpg");
    Files.writeString(file, "data");
    Files.setPosixFilePermissions(
        file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)); // 0600，无组写

    storageService.ensureGroupWritable(file);

    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
    assertThat(perms).doesNotContain(PosixFilePermission.GROUP_WRITE);
  }
}
