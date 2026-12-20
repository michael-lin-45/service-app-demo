package com.mobileagent.app.orchestration.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * decomposeByIntent LLM返回的拆解结果
 */
@Data
public class DecomposeResult {
    private List<DecomposeOperation> operations = new ArrayList<>();
    private boolean needsReplan = false;
}
