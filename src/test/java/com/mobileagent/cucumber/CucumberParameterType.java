package com.mobilebank.demo.cucumber;

import io.cucumber.java.ParameterType;

import java.util.ArrayList;
import java.util.List;

/**
 * Cucumber 公共参数类型定义
 * 用于在多个步骤定义文件中复用参数类型
 */
public class CucumberParameterType {

    /**
     * 解析逗号分隔的字符串列表
     * 例如: "张三", "李四", "王五" 会被解析为 ["张三", "李四", "王五"]
     */
    @ParameterType(".*?")
    public List<String> stringList(String listString) {
        if (listString == null || listString.trim().isEmpty()) {
            return new ArrayList<>();
        }
        List<String> result = new ArrayList<>();
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("\"([^\"]*)\"");
        java.util.regex.Matcher matcher = pattern.matcher(listString);
        while (matcher.find()) {
            result.add(matcher.group(1));
        }
        return result;
    }
}
