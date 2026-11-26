package com.openjiuwen.core.foundation.llm.modelclients;
/** Unit-only observation injection; never packaged or claimed as a real provider exchange. */
public final class ProviderDispatchFixture {
    public static void dispatch(String model){try{var scope=ProviderHttpExchange.current();if(scope!=null)scope.dispatched(model);}catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}}
}
