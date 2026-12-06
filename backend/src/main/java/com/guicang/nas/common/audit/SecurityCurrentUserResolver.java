package com.guicang.nas.common.audit;

import com.guicang.nas.common.security.AuthenticatedUser;
import java.util.Optional;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Security 版当前用户解析器：从 SecurityContext 读取用户名；未登录返回空。 取代默认解析器（认证链路接入后）。 */
@Component
public class SecurityCurrentUserResolver implements CurrentUserResolver {

  /*
   * 不能直接用 authentication.getName()：Spring Security 的 AbstractAuthenticationToken.getName()
   * 对自定义 principal 会退化成 principal.toString()，record 的 toString 得到
   * "AuthenticatedUser[username=admin, uid=1002]" 这样的调试串，被原样写进审计日志。
   * 这里显式取 AuthenticatedUser.username()，其他 principal 类型才回退到 getName()。
   */
  @Override
  public Optional<String> currentUsername() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken) {
      return Optional.empty();
    }
    String username =
        authentication.getPrincipal() instanceof AuthenticatedUser user
            ? user.username()
            : authentication.getName();
    return username == null || username.isBlank() ? Optional.empty() : Optional.of(username);
  }
}
