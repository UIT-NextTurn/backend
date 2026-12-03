package com.nextturn;

import com.nextturn.infrastructure.migration.MigrationSettings;
import com.nextturn.infrastructure.migration.TenantMigrationCli;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class BackendApplication {

    public static void main(String[] args) {
        if (MigrationSettings.isMigrationOnly(args)) {
            System.exit(new TenantMigrationCli(MigrationSettings.resolve(args)).execute());
            return;
        }
        SpringApplication.run(BackendApplication.class, args);
    }

}
