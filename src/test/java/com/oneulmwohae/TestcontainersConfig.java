package com.oneulmwohae;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfig {

    /** compose 와 같은 이미지 (db/Dockerfile). 먼저 `docker compose build` 가 되어 있어야 한다. */
    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(
                DockerImageName.parse("oneulmwohae-postgis:17").asCompatibleSubstituteFor("postgres"));
    }
}
