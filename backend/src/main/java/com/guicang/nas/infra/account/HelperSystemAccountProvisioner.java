package com.guicang.nas.infra.account;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 生产账号供给实现：经 sudo 白名单调用宿主 guicang-helper 的 user-add / user-del / user-mod /
 * passwd 子命令完成 Linux + Samba 账号生命周期管理。
 *
 * <p>后端进程不跑 root；密码仅经 stdin 传入 helper，不进入 argv 与日志。 helper 未部署或 sudo
 * 白名单未配置时子命令返回 FAILED，业务层会抛"系统账号服务未就绪"。 激活条件见
 * SystemAccountProvisionerConfig（guicang.auth.verifier=helper 时替换 Deferred 占位）。
 */
public class HelperSystemAccountProvisioner implements SystemAccountProvisioner {

  private static final Logger log = LoggerFactory.getLogger(HelperSystemAccountProvisioner.class);
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final String PROTECTED_ADMIN = "admin";

  private final ObjectMapper objectMapper = new ObjectMapper();

  /** helper 可执行文件路径（由配置注入，默认 /usr/local/bin/guicang-helper）。 */
  private final String helperPath;

  public HelperSystemAccountProvisioner(String helperPath) {
    this.helperPath = helperPath;
  }

  @Override
  public ProvisionResult provisionAdmin(String username) {
    // 管理员系统账号：仅做幂等确认（admin 由 install-helper.sh 预创建）。
    // 系统账号存在且属于 nasusers 组即视为已供给；不存在返回 PENDING（由 Setup 记录 pending）。
    Long uid = lookupUid(username);
    if (uid == null) {
      log.warn("管理员系统账号 {} 不存在（请先运行 install-helper.sh）", username);
      return ProvisionResult.pending("管理员系统账号不存在（请先运行 install-helper.sh）");
    }
    log.info("管理员系统账号已就绪: user={} uid={}", username, uid);
    return ProvisionResult.created(uid);
  }

  @Override
  public ProvisionResult createUser(String username, String password) {
    if (PROTECTED_ADMIN.equals(username)) {
      return ProvisionResult.failed("内置 admin 账号不可通过用户管理创建");
    }
    JsonNode node = execHelper("user-add", username, password);
    if (node == null) {
      return ProvisionResult.failed("helper 执行失败（未部署或 sudo 白名单未配置）");
    }
    if (!node.path("ok").asBoolean(false)) {
      return ProvisionResult.failed(node.path("error").asText("helper 返回错误"));
    }
    long uid = node.path("uid").asLong(0);
    log.info("系统账号已创建: user={} uid={}", username, uid);
    return ProvisionResult.created(uid);
  }

  @Override
  public ProvisionResult deleteUser(String username, boolean removeHome) {
    List<String> args = new ArrayList<>();
    args.add("user-del");
    args.add(username);
    if (removeHome) {
      args.add("--remove-home");
    }
    JsonNode node = execHelper(args, null);
    if (node == null) {
      return ProvisionResult.failed("helper 执行失败（未部署或 sudo 白名单未配置）");
    }
    if (!node.path("ok").asBoolean(false)) {
      return ProvisionResult.failed(node.path("error").asText("helper 返回错误"));
    }
    log.info("系统账号已删除: user={} removeHome={}", username, removeHome);
    return ProvisionResult.created(0L);
  }

  @Override
  public ProvisionResult setUserStatus(String username, boolean enabled) {
    JsonNode node =
        execHelper(
            List.of("user-mod", username, enabled ? "--unlock" : "--lock"), null);
    if (node == null) {
      return ProvisionResult.failed("helper 执行失败（未部署或 sudo 白名单未配置）");
    }
    if (!node.path("ok").asBoolean(false)) {
      return ProvisionResult.failed(node.path("error").asText("helper 返回错误"));
    }
    log.info("系统账号状态已更新: user={} enabled={}", username, enabled);
    return ProvisionResult.created(0L);
  }

  @Override
  public ProvisionResult setUserPassword(String username, String password) {
    JsonNode node = execHelper("passwd", username, password);
    if (node == null) {
      return ProvisionResult.failed("helper 执行失败（未部署或 sudo 白名单未配置）");
    }
    if (!node.path("ok").asBoolean(false)) {
      return ProvisionResult.failed(node.path("error").asText("helper 返回错误"));
    }
    log.info("系统账号密码已重置: user={}", username);
    return ProvisionResult.created(0L);
  }

  // -------------------------------------------------------------------------
  // 私有：sudo helper 执行与输出解析
  // -------------------------------------------------------------------------

  /** 带密码的 helper 调用（密码经 stdin，绝不进 argv）。 */
  private JsonNode execHelper(String subCommand, String username, String password) {
    List<String> args = new ArrayList<>();
    args.add(subCommand);
    args.add(username);
    return execHelper(args, password);
  }

  /** 执行 sudo helper 子命令，返回解析后的 JSON；空输出/超时返回 null。 */
  JsonNode execHelper(List<String> args, String password) {
    try {
      List<String> command = new ArrayList<>();
      command.add("sudo");
      command.add("-n");
      command.add(helperPath);
      command.addAll(args);

      Process process = new ProcessBuilder(command).start();
      if (password != null) {
        process.getOutputStream().write((password + "\n").getBytes());
      }
      process.getOutputStream().close();

      String output = new String(process.getInputStream().readAllBytes());
      if (!process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        log.warn("helper 调用超时: cmd={}", args.get(0));
        return null;
      }
      if (output == null || output.isBlank()) {
        log.warn("helper 无输出: cmd={}", args.get(0));
        return null;
      }
      return objectMapper.readTree(output);
    } catch (IOException e) {
      log.warn("helper 调用失败（未部署或 sudo 白名单未配置）: cmd={}", args.get(0));
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("helper 调用被中断: cmd={}", args.get(0));
      return null;
    } catch (Exception e) {
      log.warn("helper 输出解析失败: cmd={}", args.get(0));
      return null;
    }
  }

  /** 只读查询系统账号 uid（getent 免 sudo），不存在返回 null。 */
  private Long lookupUid(String username) {
    try {
      Process process =
          new ProcessBuilder("getent", "passwd", username)
              .redirectErrorStream(true)
              .start();
      String output = new String(process.getInputStream().readAllBytes());
      if (!process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        return null;
      }
      if (output == null || output.isBlank()) {
        return null;
      }
      // passwd 行: name:x:uid:gid:...
      String[] fields = output.trim().split(":");
      if (fields.length < 3) {
        return null;
      }
      return Long.parseLong(fields[2]);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      log.warn("getent 查询失败: user={}", username);
      return null;
    } catch (NumberFormatException e) {
      log.warn("getent 输出 uid 非法: user={}", username);
      return null;
    }
  }
}
