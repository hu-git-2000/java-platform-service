package com.ebpm.memory;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "ebpm.app.mode=prod",
        "ebpm.auth.jwt-secret=test-prod-jwt-secret-key",
        "ebpm.security.encryption-key=test-prod-aes-encryption-key",
        "agent.python-url=https://agent.internal.local"
})
class JavaPlatformServiceApplicationTests {

    @Test
    void contextLoads() {
    }

}
