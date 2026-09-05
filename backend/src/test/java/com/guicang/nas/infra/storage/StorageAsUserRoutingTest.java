package com.guicang.nas.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guicang.nas.common.BizException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 个人空间 asuser 路由测试：路由判定 + 端到端（临时存储根 + 仓库内 guicang-helper，root 直调，
 * 不经 sudo）。非 root 或 helper 缺失时自动跳过。
 */
class StorageAsUserRoutingTest {

  @TempDir static Path tempRoot;

  private static final String OWNER = "root";

  private static AsUserStorage asUserStorage;
  private static StorageServiceImpl enabled;
  private static StorageServiceImpl disabled;

  @BeforeAll
  static void setUp() throws Exception {
    Assumptions.assumeTrue("root".equals(System.getProperty("user.name")), "需 root 运行 helper，跳过");
    Path helper = Path.of(System.getProperty("user.dir"), "..", "scripts", "guicang-helper");
    Assumptions.assumeTrue(Files.isExecutable(helper), "helper 不存在，跳过: " + helper);
    asUserStorage = new AsUserStorage(helper.toString(), tempRoot.toString(), false);
    enabled = new StorageServiceImpl(tempRoot.toString(), "nasusers", asUserStorage, true);
    disabled = new StorageServiceImpl(tempRoot.toString(), "nasusers", asUserStorage, false);
    Files.createDirectories(tempRoot.resolve("personal/" + OWNER));
    Files.createDirectories(tempRoot.resolve("shared"));
  }

  private String p(String rel) {
    return "personal/" + OWNER + "/" + rel;
  }

  // ---------- 路由判定 ----------

  @Test
  void 开关开启时personal路径推导属主() {
    assertThat(enabled.ownerOf(p("a.txt"))).isEqualTo(OWNER);
    assertThat(enabled.ownerOf(p("docs/sub/b.txt"))).isEqualTo(OWNER);
    assertThat(enabled.ownerOf("personal/" + OWNER)).isEqualTo(OWNER);
    assertThat(enabled.ownerOf("personal")).isNull(); // 根不路由
    assertThat(enabled.ownerOf("shared/x")).isNull();
    assertThat(enabled.ownerOf("")).isNull();
  }

  @Test
  void 开关关闭时不路由() {
    assertThat(disabled.ownerOf(p("a.txt"))).isNull();
  }

  @Test
  void ownerRel去掉属主前缀() {
    assertThat(enabled.ownerRel(p("docs/sub/b.txt"), OWNER)).isEqualTo("docs/sub/b.txt");
    assertThat(enabled.ownerRel(p("a.txt"), OWNER)).isEqualTo("a.txt");
  }

  // ---------- 端到端（asuser 路由开启） ----------

  @Test
  void 上传列表读取删除全流程() throws Exception {
    enabled.upload(p("hello.txt"), bytes("你好 asuser"), -1);
    List<FileEntry> list = enabled.list(p(""));
    assertThat(list).extracting(FileEntry::name).contains("hello.txt");

    assertThat(enabled.readText(p("hello.txt"), 1024)).isEqualTo("你好 asuser");

    enabled.delete(p("hello.txt"), false);
    assertThat(enabled.list(p(""))).extracting(FileEntry::name).doesNotContain("hello.txt");
  }

  @Test
  void 上传已存在文件被拒() throws Exception {
    enabled.upload(p("dup.txt"), bytes("x"), -1);
    assertThatThrownBy(() -> enabled.upload(p("dup.txt"), bytes("y"), -1))
        .isInstanceOf(BizException.class)
        .hasMessageContaining("写入失败");
    assertThat(enabled.readText(p("dup.txt"), 1024)).isEqualTo("x");
    enabled.delete(p("dup.txt"), false);
  }

  @Test
  void 建目录重命名移动删除() throws Exception {
    enabled.mkdir(p("docs"));
    enabled.upload(p("docs/a.txt"), bytes("A"), -1);
    enabled.rename(p("docs/a.txt"), "a2.txt");
    assertThat(enabled.list(p("docs"))).extracting(FileEntry::name).contains("a2.txt");

    enabled.mkdir(p("target"));
    enabled.move(p("docs/a2.txt"), p("target"));
    assertThat(enabled.list(p("target"))).extracting(FileEntry::name).contains("a2.txt");
    assertThat(enabled.list(p("docs"))).isEmpty();

    enabled.delete(p("target"), true);
    enabled.delete(p("docs"), true);
    assertThat(enabled.list(p(""))).isEmpty();
  }

  @Test
  void 跨机制moveTo回收站与恢复() throws Exception {
    // 个人 → 顶层回收站（NIO）
    enabled.upload(p("trash-me.txt"), bytes("data"), -1);
    enabled.moveTo(p("trash-me.txt"), ".guicang-trash/t1");
    assertThat(Files.exists(tempRoot.resolve(".guicang-trash/t1"))).isTrue();
    assertThat(enabled.list(p(""))).extracting(FileEntry::name).doesNotContain("trash-me.txt");

    // 回收站 → 个人（恢复）
    enabled.moveTo(".guicang-trash/t1", p("restored.txt"));
    assertThat(enabled.readText(p("restored.txt"), 1024)).isEqualTo("data");
    assertThat(Files.exists(tempRoot.resolve(".guicang-trash/t1"))).isFalse();
    enabled.delete(p("restored.txt"), false);
  }

  @Test
  void 流式读取与物化() throws Exception {
    enabled.upload(p("vid.mp4"), bytes("1234567890"), -1);
    PersonalFileStat stat = enabled.personalStat(p("vid.mp4"));
    assertThat(stat.dir()).isFalse();
    assertThat(stat.size()).isEqualTo(10);
    assertThat(stat.mtime()).isGreaterThan(0);

    try (InputStream in = enabled.openPersonalRead(p("vid.mp4"))) {
      assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("1234567890");
    }
    Path temp = enabled.materializePersonal(p("vid.mp4"));
    assertThat(temp.getFileName().toString()).endsWith(".mp4");
    assertThat(Files.readString(temp)).isEqualTo("1234567890");
    Files.deleteIfExists(temp);
    enabled.delete(p("vid.mp4"), false);
  }

  @Test
  void 覆盖写入put() throws Exception {
    enabled.upload(p("over.txt"), bytes("AAA"), -1);
    enabled.put(p("over.txt"), bytes("BBBB"), -1);
    assertThat(enabled.readText(p("over.txt"), 1024)).isEqualTo("BBBB");
    enabled.delete(p("over.txt"), false);
  }

  private static ByteArrayInputStream bytes(String s) {
    return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
  }
}
