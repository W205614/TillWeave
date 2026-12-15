package io.tillweave;

import io.tillweave.identity.PlatformSetup;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class TillWeave {
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--init-platform".equals(args[0])) {
            PlatformSetup.initialize();
            return;
        }
        SpringApplication.run(TillWeave.class, args);
    }
}
