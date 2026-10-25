package com.bankdemo.jiuwen.result;

import com.openjiuwen.service.spec.dto.*;
import com.openjiuwen.service.spec.spi.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class BankBusinessSettlementPolicyTest {
    @Test void actualDelegateTransportFailureIsRequiredButUnknownToolsRemainUntrusted() {
        var capture = new BankBusinessResultCaptureFactory("DEMO").create("sid");
        var failure = new BusinessOperationResult("dispatch-op","delegate-call",1,"a2a_delegate",
                "FAILED","REMOTE_UNAVAILABLE","REMOTE_ERROR_CODE",null,null,null,Map.of());
        assertThat(capture.failureCandidate(projection(failure))).isNotNull();
        assertThat(capture.failureCandidate(projection(failure)).code()).isEqualTo("REMOTE_UNAVAILABLE");
        assertThat(BankBusinessResultBindings.find("a2a_delegate")).isEmpty();
        assertThat(capture.failureCandidate(projection(op("local-fake",1,"a2a_delegate","FAILED","LOCAL_FAKE")))).isNull();
    }
    @Test void selectedBankOperationIsRequiredAndRealCodeSurvives() {
        var capture = new BankBusinessResultCaptureFactory("DEMO").create("sid");
        var projection = projection(op("balance", 1, "query_balance", "FAILED", "BANK_UNAVAILABLE"));
        assertThat(capture.failureCandidate(projection).code()).isEqualTo("BANK_UNAVAILABLE");
    }
    @Test void optionalFailureDoesNotKillRequiredSuccess() {
        var profile = BusinessOperationProfile.of(Map.of(
            "helper", new BusinessOperationProfile.Entry(List.of(), List.of("helper"), List.of(), List.of(), Map.of()),
            "query_balance", new BusinessOperationProfile.Entry(List.of("query_balance"), List.of(), List.of(), List.of(), Map.of())));
        var policy = new BankBusinessSettlementPolicy(profile);
        assertThat(policy.failureCandidate(projection(op("a", 1, "helper", "FAILED", "AUX_FAILURE"),
            op("b", 1, "query_balance", "COMPLETED", "COMPLETED")))).isNull();
    }
    @Test void sameOperationRealRetryRecoversButOtherSuccessCannotHideFailure() {
        var profile = new BankBusinessResultCaptureFactory("DEMO").profile();
        var policy = new BankBusinessSettlementPolicy(profile);
        assertThat(policy.failureCandidate(projection(op("a", 2, "query_balance", "COMPLETED", "COMPLETED"),
            op("a", 1, "query_balance", "FAILED", "BANK_UNAVAILABLE")))).isNull();
        assertThat(policy.failureCandidate(projection(op("a", 1, "query_balance", "FAILED", "BANK_UNAVAILABLE"),
            op("b", 1, "query_balance", "COMPLETED", "COMPLETED"))).code()).isEqualTo("BANK_UNAVAILABLE");
    }
    @Test void unknownToolAndMissingSignatureAreNotBusinessFailures() {
        var policy = new BankBusinessSettlementPolicy(new BankBusinessResultCaptureFactory("DEMO").profile());
        assertThat(policy.failureCandidate(projection(op("a", 1, "unregistered", "FAILED", "FAKE")))).isNull();
        assertThat(policy.failureCandidate(BusinessResultProjection.waitingSource("SIGNATURE_INVALID"))).isNull();
    }
    @Test void confirmationCancellationIsNotRuntimeCancellationOrFailure() {
        var policy = new BankBusinessSettlementPolicy(new BankBusinessResultCaptureFactory("DEMO").profile());
        assertThat(policy.failureCandidate(projection(op("a", 1, "execute_transfer", "CANCELLED", "CANCELLED")))).isNull();
    }
    private static BusinessOperationResult op(String id,int attempt,String tool,String outcome,String code) {
        return new BusinessOperationResult(id,"call-"+id,attempt,tool,outcome,code,
            "FAILED".equals(outcome)?"TOOL_CODE":"CANCELLED".equals(outcome)?"CONFIRMATION_STATUS":"TOOL_STATUS",
            null,null,null,Map.of());
    }
    private static BusinessResultProjection projection(BusinessOperationResult... ops) {
        return new BusinessResultProjection("DEMO","MIXED","AVAILABLE",null,List.of(ops));
    }
}
