package com.guicang.nas.common.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.guicang.nas.common.security.AuthenticatedUser;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** 当前用户解析器测试：重点覆盖自定义 principal 不应退化为 toString。 */
class SecurityCurrentUserResolverTest {

  private final SecurityCurrentUserResolver resolver = new SecurityCurrentUserResolver();

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  /** 已登录时返回真实用户名，而不是 AuthenticatedUser[username=..., uid=...] 调试串。 */
  @Test
  void returnsPlainUsernameForAuthenticatedUserPrincipal() {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                new AuthenticatedUser("admin", 1002L), null, List.of()));

    Optional<String> username = resolver.currentUsername();

    assertTrue(username.isPresent());
    assertEquals("admin", username.get());
  }

  /** 未登录（匿名）时返回空，避免写入匿名操作者。 */
  @Test
  void returnsEmptyWhenAnonymous() {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new AnonymousAuthenticationToken(
                "key", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));

    assertTrue(resolver.currentUsername().isEmpty());
  }

  /** 无认证上下文时返回空。 */
  @Test
  void returnsEmptyWhenNoAuthentication() {
    assertTrue(resolver.currentUsername().isEmpty());
  }
}
