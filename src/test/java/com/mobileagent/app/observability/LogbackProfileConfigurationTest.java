package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;

import static org.assertj.core.api.Assertions.assertThat;

class LogbackProfileConfigurationTest {

    @Test
    void otlpAppenderIsDeclaredOnlyInsideTheOtelProfile() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document document;
        try (var input = new ClassPathResource("logback-spring.xml").getInputStream()) {
            document = factory.newDocumentBuilder().parse(input);
        }
        var xpath = XPathFactory.newInstance().newXPath();

        Number globalOtlp = (Number) xpath.evaluate(
                "count(/configuration/appender[@name='OTLP'])", document, XPathConstants.NUMBER);
        Number profiledOtlp = (Number) xpath.evaluate(
                "count(/configuration/springProfile[@name='otel']/appender[@name='OTLP'])",
                document, XPathConstants.NUMBER);

        assertThat(globalOtlp.intValue()).isZero();
        assertThat(profiledOtlp.intValue()).isEqualTo(1);
    }
}
