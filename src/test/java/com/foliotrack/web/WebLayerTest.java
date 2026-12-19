package com.foliotrack.web;

import com.foliotrack.config.CorsConfig;
import com.foliotrack.config.SecurityConfig;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.AliasFor;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// @WebMvcTest plus the app's REAL security rules. @WebMvcTest only picks up web components, not
// @Configuration classes, so without the @Import every controller test would run against Spring Boot's
// default security instead of ours. The secret is a test-only value; the real one comes from JWT_SECRET.
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@WebMvcTest(properties = "foliotrack.jwt.secret=" + WebLayerTest.TEST_JWT_SECRET)
@Import({SecurityConfig.class, CorsConfig.class})
public @interface WebLayerTest {

    String TEST_JWT_SECRET = "test-only-jwt-secret-of-at-least-32-bytes";

    @AliasFor(annotation = WebMvcTest.class, attribute = "controllers")
    Class<?>[] value() default {};
}
