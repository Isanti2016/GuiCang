package com.guicang.nas.infra.storage;

import com.guicang.nas.common.BizException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 个人空间 asuser 存储访问：经 sudo 白名单调用宿主 guicang-helper 的 asuser 子命令，
 * 以目标用户身份对其 {@code personal/<user>} 下的相对路径执行白名单文件操作。
 *
 * <p>所有操作最终都落在 {@code $STORAGE_ROOT/personal/<user>/<rel>}；路径逃逸由 helper 侧校验，
 * 本类仅负责命令行组装、进程执行、stdin 输送与 stdout/stderr 解析。
 */
@Component
public class AsUserStorage {

  private static final Logger log = LoggerFactory.getLogger(AsUserStorage.class);

  private final String helperPath;
  private final String storageRoot;
  private final boolean useSudo;

  public AsUserStorage(
      @Value("${guicang.helper.path:/usr/local/bin/guicang-helper}") String helperPath,
      @Value("${guicang.storage.root}") String storageRoot,
      @Value("${guicang.storage.asuser-sudo:true}") boolean useSudo) {
    this.helperPath = helperPath;
    this.storageRoot = storageRoot;
    this.useSudo = useSudo;
  }

  /**
   * 目录列表。
   *
   * @param username 目标用户（personal/<user> 属主）
   * @param rel personal/&lt;user&gt; 下的相对路径
   * @return 条目列表
   */
  public List<FileEntry> list(String username, String rel) {
    ExecResult r = exec("list", username, rel);
    List<FileEntry> out = new ArrayList<>();
    for (String line : r.stdout().split("\n")) {
      if (line.isBlank()) {
        continue;
      }
      String[] parts = line.split("\t");
      if (parts.length < 4) {
        continue;
      }
      boolean dir = "dir".equals(parts[0]);
      String name = parts[1];
      long size = parseLong(parts[2]);
      long mtime = parseLong(parts[3]);
      String path = (rel.isBlank() ? "" : rel + "/") + name;
      out.add(new FileEntry(name, path, dir, size, mtime, StorageServiceImpl.classify(name, dir)));
    }
    return out;
  }

  /**
   * 读取文件大小、修改时间与类型。
   *
   * @param username 目标用户
   * @param rel 相对路径
   * @return 类型/大小/修改时间（毫秒）
   */
  public PersonalFileStat stat(String username, String rel) {
    ExecResult r = exec("stat", username, rel);
    String[] parts = r.stdout().trim().split("\t");
    if (parts.length < 3) {
      throw new BizException("读取个人空间文件信息失败: " + rel);
    }
    boolean dir = "dir".equals(parts[0]);
    return new PersonalFileStat(dir, parseLong(parts[1]), parseLong(parts[2]));
  }

  /**
   * 读取小文本文件（md/txt）。
   *
   * @param username 目标用户
   * @param rel 相对路径
   * @param maxBytes 最大允许字节数
   * @return 文本内容
   */
  public String readText(String username, String rel, long maxBytes) {
    try (InputStream in = read(username, rel, 0, maxBytes + 1)) {
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      byte[] chunk = new byte[8192];
      int n;
      while ((n = in.read(chunk)) != -1) {
        buf.write(chunk, 0, n);
      }
      if (buf.size() > maxBytes) {
        throw new BizException("文本文件过大（超过 " + (maxBytes / 1024 / 1024) + "MB），请用下载查看");
      }
      return buf.toString(StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new BizException("读取文本失败: " + rel);
    }
  }

  /**
   * 流式读取（原始字节；支持 offset/length，用于下载/预览 Range）。
   *
   * <p>返回进程 stdout 流，调用方负责关闭（关闭后底层进程被销毁）。
   *
   * @param username 目标用户
   * @param rel 相对路径
   * @param offset 起始字节（0 基；&lt;0 表示全量）
   * @param length 读取字节数（&lt;=0 且 offset&gt;=0 时表示到文件尾）
   * @return 读取流
   */
  public InputStream read(String username, String rel, long offset, long length) {
    List<String> args = new ArrayList<>();
    args.add("read");
    args.add(rel);
    if (offset >= 0) {
      args.add(String.valueOf(offset));
      if (length > 0) {
        args.add(String.valueOf(length));
      }
    }
    Process process = start(command(username, args.toArray(new String[0])));
    // 消费 stderr，避免管道阻塞；进程退出码由流关闭时一并处理
    Thread errThread =
        new Thread(
            () -> {
              try (InputStream err = process.getErrorStream()) {
                byte[] b = new byte[1024];
                while (err.read(b) != -1) {
                  // 丢弃（错误由退出码在关闭时体现）
                }
              } catch (IOException ignored) {
                // 忽略
              }
            },
            "asuser-read-err-" + username);
    errThread.setDaemon(true);
    errThread.start();
    return new ProcessInputStream(process, errThread);
  }

  /**
   * 流式写入（stdin 输入；同卷 tmp + mv 原子落盘）。
   *
   * @param username 目标用户
   * @param rel 相对路径
   * @param input 内容流
   * @param expectedSize 期望字节数（&lt;0 不校验）
   * @param overwrite 目标已存在时是否覆盖（上传为 false，文本保存为 true）
   */
  public void write(
      String username, String rel, InputStream input, long expectedSize, boolean overwrite) {
    List<String> args = new ArrayList<>();
    args.add("write");
    args.add(rel);
    if (overwrite) {
      args.add("overwrite");
    }
    Process process = start(command(username, args.toArray(new String[0])));
    long written = 0;
    try (var in = process.getOutputStream()) {
      byte[] buf = new byte[8192];
      int n;
      while ((n = input.read(buf)) != -1) {
        in.write(buf, 0, n);
        written += n;
      }
    } catch (IOException e) {
      process.destroyForcibly();
      throw new BizException("个人空间写入失败: " + rel);
    }
    int code = waitExit(process);
    if (code != 0) {
      String detail = code == 2 ? "目标已存在或路径无效" : ("helper 退出码 " + code);
      String stderr;
      try {
        stderr = readAll(process.getErrorStream());
      } catch (IOException e) {
        stderr = "";
      }
      if (stderr != null && !stderr.isBlank()) {
        detail = stderr.trim();
      }
      throw new BizException("个人空间写入失败: " + rel + "（" + detail + "）");
    }
    if (expectedSize >= 0 && written != expectedSize) {
      throw new BizException("文件大小与声明不符: expected=" + expectedSize + " actual=" + written);
    }
  }

  /**
   * 新建目录（含多级）。
   *
   * @param username 目标用户
   * @param rel 相对路径
   */
  public void mkdir(String username, String rel) {
    exec("mkdir", username, rel);
  }

  /**
   * 删除文件/目录。
   *
   * @param username 目标用户
   * @param rel 相对路径
   * @param recursive 是否递归删除
   */
  public void delete(String username, String rel, boolean recursive) {
    if (recursive) {
      exec("rm", username, rel, "1");
    } else {
      exec("rm", username, rel);
    }
  }

  /**
   * 移动/重命名（目标为目录时移入并保持原名）。
   *
   * @param username 目标用户
   * @param srcRel 源相对路径
   * @param dstRel 目标相对路径
   */
  public void move(String username, String srcRel, String dstRel) {
    exec("mv", username, srcRel, dstRel);
  }

  private ExecResult exec(String fsop, String username, String... args) {
    Process process = start(command(username, prepend(fsop, args)));
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    Thread errThread =
        new Thread(
            () -> {
              try (InputStream err = process.getErrorStream()) {
                byte[] b = new byte[4096];
                int n;
                while ((n = err.read(b)) != -1) {
                  errBuf.write(b, 0, n);
                }
              } catch (IOException ignored) {
                // 忽略
              }
            },
            "asuser-err-" + fsop);
    errThread.setDaemon(true);
    errThread.start();
    String stdout;
    try {
      stdout = readAll(process.getInputStream());
    } catch (IOException e) {
      process.destroyForcibly();
      throw new BizException("个人空间操作失败（helper 调用异常）: " + fsop);
    }
    int code = waitExit(process);
    try {
      errThread.join(2000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    String stderr = errBuf.toString(StandardCharsets.UTF_8);
    if (code != 0) {
      String detail = stderr == null || stderr.isBlank() ? ("helper 退出码 " + code) : stderr.trim();
      throw new BizException("个人空间操作失败: " + fsop + "（" + detail + "）");
    }
    return new ExecResult(code, stdout, stderr);
  }

  private static String[] prepend(String head, String... rest) {
    String[] out = new String[rest.length + 1];
    out[0] = head;
    System.arraycopy(rest, 0, out, 1, rest.length);
    return out;
  }

  private ProcessBuilder command(String username, String[] args) {
    List<String> cmd = new ArrayList<>();
    if (useSudo) {
      cmd.add("sudo");
      cmd.add("-n");
    }
    cmd.add(helperPath);
    cmd.add("asuser");
    cmd.add(username);
    cmd.add("--");
    for (String a : args) {
      cmd.add(a);
    }
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.environment().put("GUICANG_STORAGE_ROOT", storageRoot);
    return pb;
  }

  private Process start(ProcessBuilder pb) {
    try {
      return pb.start();
    } catch (IOException e) {
      log.warn("asuser helper 启动失败（helper 未部署或 sudo 白名单未配置）: {}", e.getMessage());
      throw new BizException("个人空间服务未就绪（helper 不可用）");
    }
  }

  private static int waitExit(Process process) {
    try {
      return process.waitFor();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
      throw new BizException("个人空间操作被中断");
    }
  }

  private static String readAll(InputStream in) throws IOException {
    try (in) {
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      byte[] b = new byte[4096];
      int n;
      while ((n = in.read(b)) != -1) {
        buf.write(b, 0, n);
      }
      return buf.toString(StandardCharsets.UTF_8);
    }
  }

  private static long parseLong(String s) {
    try {
      return Long.parseLong(s.trim());
    } catch (NumberFormatException e) {
      return 0L;
    }
  }

  /** helper 执行结果。 */
  record ExecResult(int exitCode, String stdout, String stderr) {}

  /** 包装 helper 进程 stdout 的输入流；关闭时销毁进程。 */
  static final class ProcessInputStream extends InputStream {
    private final Process process;
    private final Thread errThread;
    private final InputStream delegate;

    ProcessInputStream(Process process, Thread errThread) {
      this.process = process;
      this.errThread = errThread;
      this.delegate = process.getInputStream();
    }

    @Override
    public int read() throws IOException {
      return delegate.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      return delegate.read(b, off, len);
    }

    @Override
    public void close() throws IOException {
      try {
        delegate.close();
      } finally {
        if (process.isAlive()) {
          process.destroy();
        }
        try {
          errThread.join(2000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }
}
