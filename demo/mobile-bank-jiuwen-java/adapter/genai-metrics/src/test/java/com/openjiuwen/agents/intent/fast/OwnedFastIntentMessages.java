package com.openjiuwen.agents.intent.fast;

import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Test-only access to the original typed directive; never a public-input imitation. */
public final class OwnedFastIntentMessages {
    private OwnedFastIntentMessages() { }
    public static List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> synthetic() {
        var state=FastIntentInvocationState.newRequest("owned input");
        state.register("fast-intent:owned-source","balance");
        var action=new InvokeToolAction("a2a_delegate",Map.of("agentName","balance","remoteInput","owned input"));
        return new ArrayList<>(List.of(new UserMessage("owned input"),new FastIntentDirectiveMessage(
                new FastIntentDirective(state.toolCallId(),1,"balance",action,state))));
    }
}
