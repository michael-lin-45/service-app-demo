package com.openjiuwen.agents.intent.deepagent;

import com.openjiuwen.core.foundation.llm.Model;

/** Test-only construction of the original package-private bridge. */
public final class OwnedSelectionBridge {
    private OwnedSelectionBridge() { }
    public static Model wrap(Model original) { return new IntentSelectionModelBridge(original); }
}
