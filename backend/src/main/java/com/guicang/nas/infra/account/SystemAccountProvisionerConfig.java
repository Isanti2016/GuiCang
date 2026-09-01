package com.guicang.nas.infra.account;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 系统账号供给器装配：生产（guicang.auth.verifier=helper）注册 Helper 实现；
 * helper 未就绪（verifier=local 等）时回退 Deferred 占位（全部 PENDING）。
 *
 * <p>注意：条件注解不能直接用在 @Component 上（Bean 装配顺序不可控），
 * 故通过 @Configuration + @Bean + @ConditionalOnProperty/@ConditionalOnMissingBean 装配。
 */
@Configuration
public class SystemAccountProvisionerConfig {

  /** 生产供给器：helper 认证模式下激活。 */
  @Bean
  @ConditionalOnProperty(
      name = "guicang.auth.verifier",
      havingValue = "helper",
      matchIfMissing = true)
  public SystemAccountProvisioner helperSystemAccountProvisioner(
      @Value("${guicang.helper.path:/usr/local/bin/guicang-helper}") String helperPath) {
    return new HelperSystemAccountProvisioner(helperPath);
  }

  /** 兜底供给器：helper 未激活时使用占位实现（返回 PENDING，业务层提示未就绪）。 */
  @Bean
  @ConditionalOnMissingBean(SystemAccountProvisioner.class)
  public SystemAccountProvisioner deferredSystemAccountProvisioner() {
    return new DeferredSystemAccountProvisioner();
  }
}
