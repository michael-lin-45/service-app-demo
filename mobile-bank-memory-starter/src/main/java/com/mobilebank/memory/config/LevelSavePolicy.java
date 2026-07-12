package com.mobilebank.memory.config;

import com.mobilebank.memory.message.MessageType;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

public class LevelSavePolicy {

    private final Set<MessageType> hotStorageTypes;
    private final Set<MessageType> coldStorageTypes;

    public LevelSavePolicy(Set<MessageType> hotStorageTypes, Set<MessageType> coldStorageTypes) {
        this.hotStorageTypes = hotStorageTypes != null ? Collections.unmodifiableSet(hotStorageTypes) : Collections.emptySet();
        this.coldStorageTypes = coldStorageTypes != null ? Collections.unmodifiableSet(coldStorageTypes) : Collections.emptySet();
    }

    public boolean shouldSaveToHot(MessageType msgType) { return hotStorageTypes.contains(msgType); }
    public boolean shouldSaveToCold(MessageType msgType) { return coldStorageTypes.contains(msgType); }

    public static LevelSavePolicy hotAndCold(MessageType... types) {
        Set<MessageType> hotTypes = types != null && types.length > 0
                ? EnumSet.copyOf(Arrays.asList(types))
                : EnumSet.allOf(MessageType.class);
        return new LevelSavePolicy(hotTypes, EnumSet.allOf(MessageType.class));
    }

    public static LevelSavePolicy coldOnly() {
        return new LevelSavePolicy(Collections.emptySet(), EnumSet.allOf(MessageType.class));
    }

    public static LevelSavePolicy hotForUser() {
        return new LevelSavePolicy(EnumSet.of(MessageType.USER), EnumSet.allOf(MessageType.class));
    }

    public static LevelSavePolicy hotForUserAndAgent() {
        return new LevelSavePolicy(EnumSet.of(MessageType.USER, MessageType.AGENT, MessageType.AGENT_SUMMARY),
                EnumSet.allOf(MessageType.class));
    }

    public static LevelSavePolicy hotForAgent() {
        return new LevelSavePolicy(EnumSet.of(MessageType.AGENT, MessageType.AGENT_SUMMARY),
                EnumSet.allOf(MessageType.class));
    }

    public static LevelSavePolicy agentOnly() {
        return new LevelSavePolicy(
                EnumSet.of(MessageType.AGENT, MessageType.AGENT_SUMMARY),
                EnumSet.allOf(MessageType.class)
        );
    }

    public static LevelSavePolicy hotForSpecificTypes(Set<MessageType> hotTypes) {
        Set<MessageType> hot = hotTypes != null && !hotTypes.isEmpty()
                ? EnumSet.copyOf(hotTypes)
                : Collections.emptySet();
        return new LevelSavePolicy(hot, EnumSet.allOf(MessageType.class));
    }

    public static LevelSavePolicy hotForSpecificTypes(Set<MessageType> hotTypes, Set<MessageType> coldTypes) {
        Set<MessageType> hot = hotTypes != null && !hotTypes.isEmpty()
                ? EnumSet.copyOf(hotTypes)
                : Collections.emptySet();
        Set<MessageType> cold = coldTypes != null && !coldTypes.isEmpty()
                ? EnumSet.copyOf(coldTypes)
                : EnumSet.allOf(MessageType.class);
        return new LevelSavePolicy(hot, cold);
    }

    public static LevelSavePolicy hotOnly(Set<MessageType> hotTypes) {
        Set<MessageType> hot = hotTypes != null && !hotTypes.isEmpty()
                ? EnumSet.copyOf(hotTypes)
                : Collections.emptySet();
        return new LevelSavePolicy(hot, Collections.emptySet());
    }

    public static LevelSavePolicy defaultPolicy() {
        return hotForUserAndAgent();
    }
}
