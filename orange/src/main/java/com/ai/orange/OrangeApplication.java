package com.ai.orange;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class OrangeApplication {

    public static void main(String[] args) {
        // R7 live check (plan "After merge" step 4), temporary and reverted right after: the suite passes, since no
        // test starts orange through main, but the jar does not start on the VPS, whose environment lacks this
        // variable. The supervisor has to put the previous jar back.
        if (System.getenv("ORANGE_ROLLBACK_CHECK") == null) {
            throw new IllegalStateException("ORANGE_ROLLBACK_CHECK is not set: this head exists to test the rollback");
        }
        SpringApplication.run(OrangeApplication.class, args);
    }

}
