package com.mobileagent.app.orchestration.node.condition;

import com.mobileagent.app.data.SubGraphProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 别名收紧：只能连同义字段；总资产/持仓被识别但不得用余额顶替。 */
class ConditionFieldProviderResolverTest {

    private static ConditionFieldProviderResolver resolver() {
        SubGraphProperties properties = new SubGraphProperties();

        SubGraphProperties.SubGraphConfigProps accountQuery = new SubGraphProperties.SubGraphConfigProps();
        accountQuery.setName("BILL_ACCOUNT_QUERY");
        accountQuery.setProvidesFields(List.of("余额", "可用余额", "剩余金额"));
        accountQuery.setUnavailableFields(List.of("总资产", "持仓"));

        SubGraphProperties.SubGraphConfigProps billQuery = new SubGraphProperties.SubGraphConfigProps();
        billQuery.setName("BILL_QUERY");
        billQuery.setProvidesFields(List.of("收入", "支出"));

        properties.setIntents(List.of(accountQuery, billQuery));
        return new ConditionFieldProviderResolver(properties);
    }

    @Test
    void aliasesStayInsideOneIntentAndExcludeUnavailableFields() {
        ConditionFieldProviderResolver resolver = resolver();

        assertThat(resolver.resolveAliasFields("剩余金额"))
                .containsExactlyInAnyOrder("余额", "可用余额");
        assertThat(resolver.resolveAliasFields("可用余额"))
                .containsExactlyInAnyOrder("余额", "剩余金额");
        assertThat(resolver.resolveAliasFields("收入"))
                .as("不得跨意图把账户字段当收入别名")
                .containsExactly("支出");
    }

    @Test
    void unavailableFieldsAreRecognizedButHaveNoAliases() {
        ConditionFieldProviderResolver resolver = resolver();

        assertThat(resolver.isDeclaredUnavailable("总资产")).isTrue();
        assertThat(resolver.isDeclaredUnavailable("账户总资产")).isTrue();
        assertThat(resolver.isDeclaredUnavailable("持仓")).isTrue();
        assertThat(resolver.isDeclaredUnavailable("可用余额")).isFalse();

        assertThat(resolver.resolveAliasFields("总资产")).isEmpty();
        assertThat(resolver.resolveAliasFields("持仓")).isEmpty();
    }
}
