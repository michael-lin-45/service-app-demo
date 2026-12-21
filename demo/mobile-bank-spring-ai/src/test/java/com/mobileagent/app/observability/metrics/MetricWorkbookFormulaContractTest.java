package com.mobileagent.app.observability.metrics;

import com.mobileagent.app.observability.PlatformInputs;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.Tag("platform-contract")
class MetricWorkbookFormulaContractTest {

    private static final Path WORKBOOK = PlatformInputs.root().resolve(Path.of("tools", "observability", "AI_Agent可观测指标体系_整合_0830V10_整改版_0910全链路口径同步_公式修复.xlsx"));
    private static final List<String> PROJECTION_SHEETS = List.of(
            "指标字典",
            "指标主数据",
            "D1_用户交互",
            "D2_运行性能",
            "D3_Agent工具链",
            "D4_服务可靠性",
            "D5_模型知识质量",
            "D6_业务价值",
            "D7_安全观测治理");

    @Test
    void projectionFormulasMustHaveValidCachesAndQuotedCrossSheetReferences() throws Exception {
        List<String> cachedErrors = new ArrayList<>();
        List<String> unquotedReferences = new ArrayList<>();
        int formulaCount = 0;

        try (ZipFile zip = new ZipFile(WORKBOOK.toFile(), StandardCharsets.UTF_8)) {
            Map<String, String> relationships = relationships(zip);
            Document workbook = parse(requiredEntry(zip, "xl/workbook.xml"));
            NodeList sheets = workbook.getElementsByTagNameNS("*", "sheet");

            for (int index = 0; index < sheets.getLength(); index++) {
                Element sheet = (Element) sheets.item(index);
                String sheetName = sheet.getAttribute("name");
                String relationshipId = sheet.getAttributeNS(
                        "http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id");
                Document sheetXml = parse(requiredEntry(zip, relationships.get(relationshipId)));
                NodeList cells = sheetXml.getElementsByTagNameNS("*", "c");

                for (int cellIndex = 0; cellIndex < cells.getLength(); cellIndex++) {
                    Element cell = (Element) cells.item(cellIndex);
                    NodeList formulas = cell.getElementsByTagNameNS("*", "f");
                    if (formulas.getLength() == 0) {
                        continue;
                    }
                    formulaCount++;
                    String reference = sheetName + "!" + cell.getAttribute("r");
                    String formula = formulas.item(0).getTextContent();
                    NodeList values = cell.getElementsByTagNameNS("*", "v");
                    String cachedValue = values.getLength() == 0 ? "" : values.item(0).getTextContent();

                    if ("e".equals(cell.getAttribute("t"))
                            || cachedValue.matches("#(?:REF!|DIV/0!|VALUE!|NAME\\?|N/A)")) {
                        cachedErrors.add(reference + "=" + cachedValue);
                    }
                    for (String projectionSheet : PROJECTION_SHEETS) {
                        if (formula.contains(projectionSheet + "!")) {
                            unquotedReferences.add(reference + " -> " + projectionSheet);
                        }
                    }
                }
            }
        }

        assertThat(formulaCount).isEqualTo(3_036);
        assertThat(cachedErrors).isEmpty();
        assertThat(unquotedReferences).isEmpty();
    }

    private static Map<String, String> relationships(ZipFile zip) throws Exception {
        Document document = parse(requiredEntry(zip, "xl/_rels/workbook.xml.rels"));
        NodeList nodes = document.getElementsByTagNameNS("*", "Relationship");
        Map<String, String> targets = new LinkedHashMap<>();
        for (int index = 0; index < nodes.getLength(); index++) {
            Element relationship = (Element) nodes.item(index);
            String target = relationship.getAttribute("Target").replace('\\', '/');
            if (target.startsWith("/")) {
                target = target.substring(1);
            } else if (!target.startsWith("xl/")) {
                target = "xl/" + target;
            }
            targets.put(relationship.getAttribute("Id"), target);
        }
        return targets;
    }

    private static InputStream requiredEntry(ZipFile zip, String name) {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) {
            throw new IllegalStateException("Missing XLSX entry: " + name);
        }
        try {
            return zip.getInputStream(entry);
        } catch (Exception exception) {
            throw new IllegalStateException("Cannot read XLSX entry: " + name, exception);
        }
    }

    private static Document parse(InputStream input) throws Exception {
        try (InputStream stream = input) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return factory.newDocumentBuilder().parse(stream);
        }
    }
}
