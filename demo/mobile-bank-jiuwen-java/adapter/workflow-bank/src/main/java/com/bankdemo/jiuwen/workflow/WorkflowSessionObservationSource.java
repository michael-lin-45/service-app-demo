package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.NativeExecutionMeter;
import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Bank-owned request evidence around the existing meter. No new meter, SDK identity or publisher. */
final class WorkflowSessionObservationSource implements NativeExecutionMeter {
    private static final Set<String> INTENTS=Set.of("TRANSFER","WEALTH_FILTER","WEALTH_RECOMMEND","WEALTH_INTERPRET",
            "BILL_ACCOUNT_QUERY","WEALTH_PURCHASE","WEALTH_PORTFOLIO_COMPARE","CHAT","ORCHESTRATION","UNKNOWN","UNSUPPORTED","ROUTING_CLARIFICATION");
    enum Role { DOMAIN, CONTEXT, SUBGRAPH, L2 }
    record Key(String session,String turn,String request,String trace) {
        Key {
            if(session==null||!session.matches("[A-Za-z0-9_.:-]{1,128}")||!uuid(turn)||!uuid(request)
                    ||trace==null||!trace.matches("[0-9a-f]{32}"))throw new IllegalArgumentException("SESSION_SOURCE_IDENTITY_INVALID");
        }
        static Key of(TrustedExecution.P05RequestContext value) {
            return value==null?null:new Key(value.sessionId(),value.turnId(),value.requestId(),value.traceId());
        }
    }
    record Snapshot(Map<String,Object> fields,String tokenState,int startedModels) {
        Snapshot {fields=Map.copyOf(fields);}
    }
    private final NativeExecutionMeter delegate;
    private final Map<Key,Turn> active=new ConcurrentHashMap<>();
    WorkflowSessionObservationSource(NativeExecutionMeter delegate){this.delegate=Objects.requireNonNull(delegate);}
    synchronized Turn open(Key key) {
        Objects.requireNonNull(key);
        var turn=new Turn(key);
        var existing=active.get(key);
        if(existing!=null){turn.gap=true;existing.sourceGap();}
        else if(active.size()>=8)turn.gap=true;
        else active.put(key,turn);
        return turn;
    }
    final class Turn implements AutoCloseable {
        final Key key;
        private final List<String> roles=new ArrayList<>();
        private final Map<String,Model> models=new LinkedHashMap<>();
        private String intent;
        private boolean intentConflict,pathGap,gap,closed;
        private Snapshot frozen;
        Turn(Key key){this.key=key;}
        synchronized void selectedIntent(String actual) {
            if(frozen!=null||closed)return;
            if(!INTENTS.contains(actual==null?"":actual)){intentConflict=true;return;}
            if(intent!=null&&!intent.equals(actual))intentConflict=true;
            intent=actual;
        }
        synchronized void entered(Role role,String l2Intent) {
            if(frozen!=null||closed)return;
            if(role==null||roles.size()>=16){pathGap=true;return;}
            String value=switch(role){case DOMAIN->"L0:DomainRouter";case CONTEXT->"L1:ContextRouter";case SUBGRAPH->"L1:SubGraphRouter";
                case L2->INTENTS.contains(l2Intent==null?"":l2Intent)?"L2:"+l2Intent:null;};
            if(value==null){pathGap=true;return;}roles.add(value);
        }
        synchronized Model begin(String id) {
            if(frozen!=null||closed)return null;
            if(!uuid(id)||models.size()>=32||models.containsKey(id)){gap=true;return null;}
            var model=new Model(this);models.put(id,model);return model;
        }
        synchronized void sourceGap(){if(frozen==null&&!closed)gap=true;}
        synchronized Snapshot freeze() {
            if(frozen!=null)return frozen;
            Map<String,Object> fields=new LinkedHashMap<>();
            if(intent!=null&&!intentConflict)fields.put("intent",intent);
            String path=String.join(" → ",roles);
            if(!roles.isEmpty()&&!pathGap&&path.length()<=512)fields.put("agent_path",path);
            String state=gap?"SOURCE_GAP":models.isEmpty()?"NOT_OBSERVED":"AVAILABLE";
            long total=0;
            if("AVAILABLE".equals(state)) for(var model:models.values()) {
                if(!model.finished||!model.pairedStart){state="INCOMPLETE";break;}
                var usage=model.usage;
                if(model.conflict||usage==null||!"PRESENT".equals(usage.inputState())||!"PRESENT".equals(usage.outputState())
                        ||usage.inputTokens()==null||usage.outputTokens()==null||usage.inputTokens()<0||usage.outputTokens()<0){state="UNQUALIFIED";break;}
                try{total=Math.addExact(total,Math.addExact(usage.inputTokens(),usage.outputTokens()));}
                catch(ArithmeticException overflow){state="OUT_OF_RANGE";break;}
                if(total>Integer.MAX_VALUE){state="OUT_OF_RANGE";break;}
            }
            if("AVAILABLE".equals(state))fields.put("tokens",(int)total);
            frozen=new Snapshot(fields,state,models.size());return frozen;
        }
        public synchronized void close(){closed=true;active.remove(key,this);}
    }
    private static final class Model {
        final Turn owner;
        boolean pairedStart,finished,conflict;
        TrustedExecution.TrustedProviderUsage usage;
        Model(Turn owner){this.owner=owner;}
        void started(long epoch) {synchronized(owner){if(owner.frozen==null&&!owner.closed&&!finished)pairedStart=epoch>0;}}
        void usage(TrustedExecution.TrustedProviderUsage next) {
            synchronized(owner){
                if(owner.frozen!=null||owner.closed||finished)return;
                if(next==null||next.sourceVersion()==null||next.sourceVersion().isBlank()){conflict=true;return;}
                if(usage!=null&&(!Objects.equals(usage.sourceVersion(),next.sourceVersion())
                        ||usage.responseId()!=null&&next.responseId()!=null&&!usage.responseId().equals(next.responseId())))conflict=true;
                boolean keepIn=usage!=null&&"MISSING".equals(next.inputState()),keepOut=usage!=null&&"MISSING".equals(next.outputState());
                usage=new TrustedExecution.TrustedProviderUsage(next.sourceVersion(),next.responseId()!=null?next.responseId():usage==null?null:usage.responseId(),
                        keepIn?usage.inputState():next.inputState(),keepIn?usage.inputTokens():next.inputTokens(),
                        keepOut?usage.outputState():next.outputState(),keepOut?usage.outputTokens():next.outputTokens());
            }
        }
        void finished(TrustedExecution.TrustedLlmCompletion completion) {
            synchronized(owner){
                if(owner.frozen!=null||owner.closed||finished)return;
                finished=true;
                if(completion==null||completion.nanos()<0||completion.outcome()==null
                        ||!Set.of(TrustedExecution.COMPLETED,TrustedExecution.FAILED,TrustedExecution.CANCELLED).contains(completion.outcome()))conflict=true;
            }
        }
    }
    private static boolean uuid(String value){return value!=null&&value.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");}
    @Override public LlmMeasurement beginLlm(TrustedExecution.TrustedLlmCall call) {
        Turn turn=null;Model observed=null;
        try{turn=call==null?null:active.get(Key.of(call.p05Request()));if(turn!=null)observed=turn.begin(call.modelExecutionId());}catch(RuntimeException ignored){}
        final Model model=observed;
        LlmMeasurement original;
        try{original=delegate.beginLlm(call);}catch(RuntimeException|Error failure){if(model!=null)model.owner.sourceGap();throw failure;}
        if(original==null){if(model!=null)model.owner.sourceGap();return null;}
        if(model==null)return original;
        return new LlmMeasurement(){
            public void startedAt(long at){original.startedAt(at);}
            public void providerStartedAt(long mono,long epoch){original.providerStartedAt(mono,epoch);model.started(epoch);}
            public void providerUsage(TrustedExecution.TrustedProviderUsage usage){original.providerUsage(usage);model.usage(usage);}
            public void providerExchange(TrustedExecution.ProviderExchangeObservation value){original.providerExchange(value);}
            public void firstOutput(long at){original.firstOutput(at);}
            public void finish(TrustedExecution.TrustedLlmCompletion completion){
                try{original.finish(completion);}
                catch(RuntimeException|Error failure){model.owner.sourceGap();throw failure;}
                finally{model.finished(completion);}
            }
        };
    }
    @Override public AgentMeasurement beginAgent(TrustedExecution.TrustedAgentCall call){return delegate.beginAgent(call);}
    @Override public void toolExecuted(TrustedExecution.TrustedToolExecution tool){delegate.toolExecuted(tool);}
    @Override public boolean exporting(){return delegate.exporting();}
    @Override public boolean recordingEnabled(){return delegate.recordingEnabled();}
}
