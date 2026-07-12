package com.mobilebank.memory;

import java.util.Objects;

public class IntentKey {

    private String domain;
    private String intent;

    public IntentKey() {
    }

    public IntentKey(String domain, String intent) {
        this.domain = domain;
        this.intent = intent;
    }

    public static IntentKey of(String domain, String intent) {
        return new IntentKey(domain, intent);
    }

    public String getDomain() { return domain; }
    public void setDomain(String domain) { this.domain = domain; }
    public String getIntent() { return intent; }
    public void setIntent(String intent) { this.intent = intent; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        IntentKey intentKey = (IntentKey) o;
        return Objects.equals(domain, intentKey.domain) && Objects.equals(intent, intentKey.intent);
    }

    @Override
    public int hashCode() { return Objects.hash(domain, intent); }

    @Override
    public String toString() { return "IntentKey{" + domain + ":" + intent + "}"; }
}
