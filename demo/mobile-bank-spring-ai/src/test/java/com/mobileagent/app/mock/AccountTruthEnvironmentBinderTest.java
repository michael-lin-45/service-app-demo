package com.mobileagent.app.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 库路径三种配置来源的解析与优先级：命令行 &gt; 环境变量 &gt; 系统属性 &gt; 开发期自动发现。
 *
 * <p>此前只认 {@code System.getProperty} / {@code System.getenv}，导致 Spring Boot 的
 * {@code --workflow.bank.account.db=...}（走 {@code Environment}）不生效。</p>
 */
class AccountTruthEnvironmentBinderTest {

    private static final String KEY = AccountTruthProvider.DB_PROPERTY;
    private static final String ENV_KEY = AccountTruthProvider.DB_ENV;

    @TempDir
    Path tempDir;

    @BeforeEach
    void clearProvider() {
        AccountTruthProvider.configure(null, null);
        System.clearProperty(KEY);
    }

    @AfterEach
    void resetProvider() {
        AccountTruthProvider.configure(null, null);
        System.clearProperty(KEY);
    }

    /** 按名字放入 property source；Spring 默认已带 systemProperties/systemEnvironment。 */
    private static void put(StandardEnvironment environment, String name, String key, String value) {
        MapPropertySource source = new MapPropertySource(name, Map.of(key, value));
        if (environment.getPropertySources().contains(name)) {
            environment.getPropertySources().replace(name, source);
        } else {
            environment.getPropertySources().addFirst(source);
        }
    }

    @Test
    void commandLineArgumentWinsOverEnvironmentAndSystemProperty() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        StandardEnvironment environment = new StandardEnvironment();
        put(environment, "systemProperties", KEY, "C:/not-used/system.db");
        put(environment, "systemEnvironment", ENV_KEY, "C:/not-used/env.db");
        put(environment, "commandLineArgs", KEY, db.toString());

        new AccountTruthEnvironmentBinder(environment);

        AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
        assertThat(location.path()).isEqualTo(db.toAbsolutePath().normalize());
        assertThat(location.source()).isEqualTo(AccountTruthProvider.PathSource.CONFIGURED);
        assertThat(location.origin()).isEqualTo(AccountTruthProvider.ORIGIN_COMMAND_LINE);
        System.out.println("[verified] command-line origin=" + location.origin() + " db=" + location.path());
    }

    @Test
    void environmentVariableWinsOverSystemProperty() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        StandardEnvironment environment = new StandardEnvironment();
        put(environment, "systemProperties", KEY, "C:/not-used/system.db");
        put(environment, "systemEnvironment", ENV_KEY, db.toString());

        new AccountTruthEnvironmentBinder(environment);

        AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
        assertThat(location.path()).isEqualTo(db.toAbsolutePath().normalize());
        assertThat(location.origin()).isEqualTo(AccountTruthProvider.ORIGIN_ENVIRONMENT_VARIABLE);
        System.out.println("[verified] env-var origin=" + location.origin() + " db=" + location.path());
    }

    @Test
    void systemPropertyWorksOnItsOwn() throws Exception {
        Path db = AccountTruthFixture.create(tempDir);
        StandardEnvironment environment = new StandardEnvironment();
        put(environment, "systemProperties", KEY, db.toString());

        new AccountTruthEnvironmentBinder(environment);

        AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
        assertThat(location.path()).isEqualTo(db.toAbsolutePath().normalize());
        assertThat(location.origin()).isEqualTo(AccountTruthProvider.ORIGIN_SYSTEM_PROPERTY);
        System.out.println("[verified] system-property origin=" + location.origin() + " db=" + location.path());
    }

    @Test
    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
    void noConfigurationFallsBackToAutoDiscovery() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove("systemProperties");
        environment.getPropertySources().remove("systemEnvironment");

        new AccountTruthEnvironmentBinder(environment);

        Path db = AccountTruthFixture.create(Files.createDirectories(tempDir.resolve("scripts/wealth/db")));
        Path module = Files.createDirectories(tempDir.resolve("demo/mobile-bank-spring-ai"));
        String original = System.setProperty("user.dir", module.toString());
        try {
            AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
            assertThat(location.path()).isEqualTo(db);
            assertThat(location.source()).isEqualTo(AccountTruthProvider.PathSource.AUTO_DISCOVERED);
            assertThat(location.origin()).isEqualTo(AccountTruthProvider.ORIGIN_AUTO_DISCOVERY);
        } finally {
            System.setProperty("user.dir", original);
        }
    }

    @Test
    void configuredButMissingFileIsNotAvailableAndDoesNotFallBack() {
        StandardEnvironment environment = new StandardEnvironment();
        put(environment, "commandLineArgs", KEY, tempDir.resolve("missing.db").toAbsolutePath().toString());

        new AccountTruthEnvironmentBinder(environment);

        AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
        assertThat(location.available()).isFalse();
        assertThat(location.source()).isEqualTo(AccountTruthProvider.PathSource.NONE);
        assertThat(location.origin()).isEqualTo(AccountTruthProvider.ORIGIN_COMMAND_LINE);
    }
}
