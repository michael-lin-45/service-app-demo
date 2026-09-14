package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 日志编码与落盘契约（LOG-001 ~ LOG-004）。
 *
 * <p>背景：本机 JDK17 的 {@code file.encoding = Cp1252}，而 Spring Boot 的
 * {@code defaults.xml} 把 {@code CONSOLE_LOG_CHARSET} 默认取 {@code ${file.encoding}}。
 * 若不在应用侧显式指定 UTF-8，中文会被编码器按 REPLACE 策略写成字面 {@code ?}（不是终端显示问题，
 * 是字节级损坏，落盘的日志同样不可读）。本测试把这条契约钉死，防止日后被"顺手改回去"。</p>
 *
 * <p>同理：{@code logging.file.name} 若没有对应的 FILE appender 就是死配置，本测试一并守住。</p>
 */
class LoggingCharsetConfigurationTest {

    private static final String UTF_8 = "UTF-8";

    private List<PropertySource<?>> loadApplicationYml() throws Exception {
        return new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"));
    }

    private String ymlValue(String key) throws Exception {
        for (PropertySource<?> source : loadApplicationYml()) {
            Object value = source.getProperty(key);
            if (value != null) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    private Document loadLogback() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        try (var input = new ClassPathResource("logback-spring.xml").getInputStream()) {
            return factory.newDocumentBuilder().parse(input);
        }
    }

    /** LOG-001：控制台与文件两支都必须显式 UTF-8，不得依赖 file.encoding。 */
    @Test
    void logCharsetsAreExplicitlyUtf8() throws Exception {
        assertThat(ymlValue("logging.charset.console"))
                .as("logging.charset.console 必须显式 UTF-8，否则 CONSOLE_LOG_CHARSET 会回落到 file.encoding")
                .isEqualTo(UTF_8);
        assertThat(ymlValue("logging.charset.file"))
                .as("logging.charset.file 必须显式 UTF-8，否则 FILE_LOG_CHARSET 会回落到 file.encoding")
                .isEqualTo(UTF_8);
    }

    /** LOG-002：`logging.file.name` 只有配上 FILE appender 才真的生效（配置项存在 ≠ 生效）。 */
    @Test
    void fileAppenderExistsSoConfiguredLogFileIsHonored() throws Exception {
        var document = loadLogback();
        var xpath = XPathFactory.newInstance().newXPath();

        Number fileAppenders = (Number) xpath.evaluate(
                "count(/configuration/appender[@name='FILE'])", document, XPathConstants.NUMBER);
        assertThat(fileAppenders.intValue())
                .as("logging.file.name 已声明，必须存在 FILE appender 承接，否则是死配置")
                .isEqualTo(1);

        String file = (String) xpath.evaluate(
                "/configuration/appender[@name='FILE']/file/text()", document, XPathConstants.STRING);
        assertThat(file)
                .as("FILE appender 的目标文件必须来自 logging.file.name 映射出的 LOG_FILE（带相对路径兜底）")
                .contains("LOG_FILE");
        assertThat(file)
                .as("FILE appender 不得写死绝对路径（曾遗留 D:/mobile-agent/... 这类他机路径）")
                .doesNotContain(":/");
    }

    /** LOG-003：文件日志沿用与控制台同一条脱敏通道，不得绕过治理。 */
    @Test
    void fileAppenderSharesTheSameRedactingFilterAsConsole() throws Exception {
        var document = loadLogback();
        var xpath = XPathFactory.newInstance().newXPath();

        for (String appender : new String[]{"CONSOLE", "FILE"}) {
            Number filters = (Number) xpath.evaluate(
                    "count(/configuration/appender[@name='" + appender + "']/filter"
                            + "[@class='com.mobileagent.app.observability.security.RedactingLogFilter'])",
                    document, XPathConstants.NUMBER);
            assertThat(filters.intValue())
                    .as(appender + " appender 必须挂 RedactingLogFilter（脱敏是硬约束，不能只保护控制台）")
                    .isEqualTo(1);
        }
    }

    /** LOG-004：落盘文件必须是相对路径，避免换机器后写到不存在的目录。 */
    @Test
    void configuredLogFileIsNotAnAbsoluteForeignPath() throws Exception {
        String file = ymlValue("logging.file.name");
        assertThat(file).isNotNull();
        // 注意：AssertJ 的 doesNotMatch 是全匹配语义，必须写成 ".*" 结尾的完整模式才对
        assertThat(file.replace('\\', '/'))
                .as("logging.file.name 不得使用绝对路径（曾指向他机目录 D:/mobile-agent/...，换机即失效）")
                .doesNotMatch("^[A-Za-z]:/.*");
    }
}
