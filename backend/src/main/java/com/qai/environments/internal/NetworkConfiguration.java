package com.qai.environments.internal;

import com.qai.common.net.UrlPolicy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class NetworkConfiguration {

    @Bean
    UrlPolicy urlPolicy() {
        return new UrlPolicy(UrlPolicy.Resolver.SYSTEM);
    }
}
