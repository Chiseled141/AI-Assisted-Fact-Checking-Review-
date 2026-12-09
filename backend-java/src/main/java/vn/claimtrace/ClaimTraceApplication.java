package vn.claimtrace;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class ClaimTraceApplication {
    public static void main(String[] args) {
        SpringApplication.run(ClaimTraceApplication.class, args);
    }
}
