package com.ai.orange;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    @Bean
    @ServiceConnection
    public PostgreSQLContainer postgresContainer() {
        return postgres();
    }

    /**
     * The tests' Postgres, its start tried up to three times: in the Docker of an evidence container, which runs
     * under sysbox, a container's start fails now and then for no reason of its own (nestybox/sysbox#1069).
     */
    public static PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine")).withStartupAttempts(3);
    }

}
