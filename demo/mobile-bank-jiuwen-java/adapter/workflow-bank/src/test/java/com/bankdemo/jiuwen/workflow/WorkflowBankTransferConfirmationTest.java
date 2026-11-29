package com.bankdemo.jiuwen.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.context.Context;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkflowBankTransferConfirmationTest {
    @TempDir
    Path dataDir;

    @Test
    void incompleteShortcutCollectsRecipientAndAmountBeforeShowingConfirmAndCallingMockOnce() throws Exception {
        WorkflowBankChatController controller = controller();
        try {
            WorkflowRequestContext request = request("transfer-confirm");

            Object recipientPrompt = executeTransfer(controller, "I want to transfer money", request);
            assertThat(question(recipientPrompt)).contains("Who would you like to transfer to?");

            Object amountPrompt = executeTransfer(controller, "Tom", request);
            assertThat(question(amountPrompt)).contains("How much would you like to transfer?");

            Object confirmation = executeTransfer(controller, "1.00", request);
            assertThat(question(confirmation)).contains("Recipient: Tom", "Transfer amount: CNY 1.00")
                    .contains("Reply Confirm or Cancel");

            Object receipt = executeTransfer(controller, "Confirm", request);
            assertThat(question(receipt)).isNull();
            assertThat(summary(receipt)).contains("Tom", "1.00", "TR-DEMO-0001");

            Object duplicate = executeTransfer(controller, "Confirm", request);
            assertThat(summary(duplicate)).contains("already submitted");
        } finally {
            closeControllerResources(controller);
        }
    }

    @Test
    void completeDetailsStillRequireConfirmationAndCancellationOrMissingAmountDoNotReturnReceipt() throws Exception {
        WorkflowBankChatController controller = controller();
        try {
            WorkflowRequestContext complete = request("transfer-cancel");
            Object confirmation = executeTransfer(controller, "Transfer 1.00 to Tom", complete);
            assertThat(question(confirmation)).contains("Recipient: Tom", "Transfer amount: CNY 1.00");

            Object cancelled = executeTransfer(controller, "Cancel", complete);
            assertThat(summary(cancelled)).contains("No transfer tool was called")
                    .doesNotContain("TR-DEMO-0001");

            WorkflowRequestContext missing = request("transfer-missing-amount");
            Object amountPrompt = executeTransfer(controller, "Transfer to Tom", missing);
            assertThat(question(amountPrompt)).contains("How much would you like to transfer?");

            Object blockedConfirm = executeTransfer(controller, "Confirm", missing);
            assertThat(question(blockedConfirm)).contains("How much would you like to transfer?");
            assertThat(summary(blockedConfirm)).doesNotContain("TR-DEMO-0001");
        } finally {
            closeControllerResources(controller);
        }
    }

    private WorkflowBankChatController controller() throws Exception {
        return new WorkflowBankChatController(false, "transfer-test", "", "", dataDir.toString(),
                "", 1.0, "deterministic", "", "", "unused-model", "", "", "");
    }

    private static WorkflowRequestContext request(String sessionId) {
        return new WorkflowRequestContext(WorkflowBankApplication.SYSTEM_KEY, WorkflowBankApplication.PRODUCER, sessionId,
                "turn-" + sessionId, Context.root());
    }

    private static Object executeTransfer(WorkflowBankChatController controller, String message,
            WorkflowRequestContext request) throws Exception {
        Method method = WorkflowBankChatController.class.getDeclaredMethod(
                "executeTransfer", String.class, WorkflowRequestContext.class);
        method.setAccessible(true);
        try {
            return method.invoke(controller, message, request);
        } catch (InvocationTargetException invocationFailure) {
            Throwable cause = invocationFailure.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw invocationFailure;
        }
    }

    private static String question(Object execution) throws Exception {
        return component(execution, "question");
    }

    private static String summary(Object execution) throws Exception {
        return component(execution, "summary");
    }

    private static String component(Object execution, String name) throws Exception {
        Method accessor = execution.getClass().getDeclaredMethod(name);
        accessor.setAccessible(true);
        return (String) accessor.invoke(execution);
    }

    private static void closeControllerResources(WorkflowBankChatController controller) throws Exception {
        for (Field field : WorkflowBankChatController.class.getDeclaredFields()) {
            field.setAccessible(true);
            Object value = field.get(controller);
            if (value instanceof AutoCloseable closeable) {
                closeable.close();
            }
        }
    }
}
