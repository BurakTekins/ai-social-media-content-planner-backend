package com.globalcodelabs.socialmediaplanner.studio;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "studio.enabled", havingValue = "true")
public class StudioSessionConfiguration {
    @Bean
    ServletContextInitializer studioCookie(@Value("${studio.cookie-secure:true}") boolean secure) {
        return context -> {
            var cookie = context.getSessionCookieConfig();
            cookie.setName("planner_session");
            cookie.setHttpOnly(true);
            cookie.setSecure(secure);
            cookie.setAttribute("SameSite", "Strict");
        };
    }
}
