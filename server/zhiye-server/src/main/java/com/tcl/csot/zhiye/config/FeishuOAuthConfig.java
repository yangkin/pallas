package com.tcl.csot.zhiye.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(FeishuOAuthProperties.class)
public class FeishuOAuthConfig {
}
