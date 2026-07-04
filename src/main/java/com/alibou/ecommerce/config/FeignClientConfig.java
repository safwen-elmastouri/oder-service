package com.alibou.ecommerce.config;

import feign.RequestInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Configuration
public class FeignClientConfig {

  /**
   * Order-service's Feign clients (CustomerClient, PaymentClient) call back
   * out through the gateway, which now requires a JWT on every request
   * (see SECURITY_PLAN.md). Without this, the gateway would 401 every
   * internal call order-service makes while handling createOrder — the
   * caller's own token is still valid for those calls, so we just forward it.
   */
  @Bean
  public RequestInterceptor authorizationForwardingInterceptor() {
    return template -> {
      if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
        return;
      }
      String authHeader = attrs.getRequest().getHeader("Authorization");
      if (authHeader != null) {
        template.header("Authorization", authHeader);
      }
    };
  }
}
