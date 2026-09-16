package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class TransferReceiverParserTest {

    @Test
    void acceptsShortNameWhenModelDidNotExtractReceiver() {
        assertThat(TransferReceiverParser.fromDirectAnswer("小白")).isEqualTo("小白");
    }

    @Test
    void trimsDecorativeQuotesAndPunctuation() {
        assertThat(TransferReceiverParser.fromDirectAnswer("“李小白。”")).isEqualTo("李小白");
    }

    @Test
    void recognizesShortNameOnlyForAnActiveTransferReceiverQuestion() {
        assertThat(TransferReceiverParser.isDirectAnswerToReceiverQuestion(
                "TRANSFER", "请问您要转给谁？", "小白")).isTrue();
        assertThat(TransferReceiverParser.isDirectAnswerToReceiverQuestion(
                "BILL_QUERY", "请问您要转给谁？", "小白")).isFalse();
        assertThat(TransferReceiverParser.isDirectAnswerToReceiverQuestion(
                "TRANSFER", "请问您要转给谁？", "转账111元，备注：22")).isFalse();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ", "100", "100元", "转账111元，备注：22", "余额查询",
            "算了", "取消转账", "不转了"
    })
    void rejectsNonReceiverAnswers(String input) {
        assertThat(TransferReceiverParser.fromDirectAnswer(input)).isNull();
    }
}
