package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;

/** One actual HTTP response only. Metadata Sink and business response are never used as this decoder's buffer. */
final class SpringRawResponseHop implements ReasoningCapture.RawTerminalControl {
    private static final int MAX_FRAME=65536,MAX_SOURCE=65536;
    private static final ObjectMapper JSON=new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    enum State { OPEN, TERMINAL_SEEN, WAITING_SDK, COMPLETE, FAILED, CANCELLED }
    private final ReasoningProfileRegistry.Binding binding;
    private final ReasoningCapture.RawLease lease;
    private final boolean streaming;
    private final byte[] line=new byte[MAX_FRAME],frame=new byte[MAX_FRAME];
    private int lineLength,frameLength,sourceBytes;
    private boolean finishReason,sdkTerminalConsumed,sdkSuccess;
    private final boolean sdkOwner;
    private ReasoningCapture.RawEndProof pendingProof,completionProof;
    private State state=State.OPEN;
    SpringRawResponseHop(ReasoningProfileRegistry.Binding binding,ReasoningCapture.RawLease lease){this(binding,lease,false);}
    SpringRawResponseHop(ReasoningProfileRegistry.Binding binding,ReasoningCapture.RawLease lease,boolean sdkOwner){
        this.sdkOwner=sdkOwner;this.binding=binding;this.lease=lease;streaming=binding.route().mode()==ReasoningProfileRegistry.Mode.STREAM;
        if(binding.route().protocol()!=ReasoningProfileRegistry.Protocol.CHAT||binding.dialect().chatKind!=ReasoningFrameDecoder.Kind.RAW_REASONING)failed();
    }
    synchronized void feed(byte[] bytes,int offset,int length){
        if(state!=State.OPEN&&state!=State.TERMINAL_SEEN)return;
        try{
            java.util.Objects.checkFromIndexSize(offset,length,bytes.length);
            for(int i=offset;i<offset+length;i++){
                if(!streaming){if(frameLength==frame.length){failed();return;}frame[frameLength++]=bytes[i];}
                else if(bytes[i]=='\n'){if(!endLine())return;}
                else{if(lineLength==line.length){failed();return;}line[lineLength++]=bytes[i];}
            }
        }catch(RuntimeException ignored){failed();}
    }
    private boolean endLine(){
        int n=lineLength;if(n>0&&line[n-1]=='\r')n--;
        if(n==0){Arrays.fill(line,0,lineLength,(byte)0);lineLength=0;return endFrame();}
        if(n>=5&&line[0]=='d'&&line[1]=='a'&&line[2]=='t'&&line[3]=='a'&&line[4]==':'){
            int start=n>5&&line[5]==' '?6:5;int count=n-start;
            if(frameLength+count+(frameLength==0?0:1)>frame.length){failed();return false;}
            if(frameLength!=0)frame[frameLength++]='\n';System.arraycopy(line,start,frame,frameLength,count);frameLength+=count;
        }
        Arrays.fill(line,0,lineLength,(byte)0);lineLength=0;return true;
    }
    private boolean endFrame(){
        if(frameLength==0)return true;
        try{
            // Only the ASCII protocol control is trimmed; reasoning text is never normalized.
            int start=0,end=frameLength;while(start<end&&(frame[start]&255)<=32)start++;while(end>start&&(frame[end-1]&255)<=32)end--;
            boolean done=end-start==6&&frame[start]=='['&&frame[start+1]=='D'&&frame[start+2]=='O'&&frame[start+3]=='N'&&frame[start+4]=='E'&&frame[start+5]==']';
            if(done){
                if(state!=State.OPEN||!finishReason){failed();return false;}state=State.TERMINAL_SEEN;return true;
            }
            if(state!=State.OPEN){failed();return false;}
            return jsonFrame(frame,frameLength);
        }finally{Arrays.fill(frame,0,frameLength,(byte)0);frameLength=0;}
    }
    private boolean jsonFrame(byte[] bytes,int length){
        try{
            JsonNode root;try(var parser=JSON.getFactory().createParser(bytes,0,length)){root=JSON.readTree(parser);if(parser.nextToken()!=null){failed();return false;}}
            if(!ReasoningFrameDecoder.matchesResponseModel(root,binding.route().model())){failed();return false;}
            JsonNode choices=root.path("choices");if(!choices.isArray()||choices.size()>1){failed();return false;}
            if(choices.isEmpty())return true;
            JsonNode choice=choices.get(0),index=choice.get("index");
            if(index!=null&&(!index.isIntegralNumber()||!index.canConvertToInt()||index.intValue()!=0)){failed();return false;}
            JsonNode value=ReasoningFrameDecoder.chatChoiceField(root,0,streaming,binding.dialect());
            if(value!=null&&!value.isMissingNode()&&!value.isNull()){
                if(!value.isTextual()||!scalar(value.textValue())){failed();return false;}
                String text=value.textValue();
                if(!text.isEmpty()){
                    if(finishReason){failed();return false;}
                    byte[] utf8=text.getBytes(StandardCharsets.UTF_8);int count=utf8.length;Arrays.fill(utf8,(byte)0);
                    if(count>MAX_SOURCE-sourceBytes||!lease.text(text)){failed();return false;}sourceBytes+=count;
                }
            }
            JsonNode finish=choice.get("finish_reason");
            if(finish!=null&&!finish.isNull()){
                if(!finish.isTextual()||!(finish.textValue().equals("stop")||finish.textValue().equals("tool_calls"))){failed();return false;}
                finishReason=true;
            }
            return true;
        }catch(java.io.IOException|RuntimeException ignored){failed();return false;}
    }
    synchronized void bodyComplete(){
        if(state!=State.OPEN&&state!=State.TERMINAL_SEEN)return;
        try{
            if(streaming){if(lineLength>0&&!endLine())return;if(frameLength>0&&!endFrame())return;if(state!=State.TERMINAL_SEEN){failed();return;}}
            else if(!jsonFrame(frame,frameLength)||!finishReason){failed();return;}
            pendingProof=ReasoningCapture.RawEndProof.PROVIDER_HTTP_BODY_COMPLETE;
            if(sdkOwner){state=State.WAITING_SDK;clear();if(sdkSuccess)publishComplete();}else publishComplete();
        }catch(RuntimeException ignored){failed();}
    }
    private void publishComplete(){
        try{lease.complete(pendingProof);completionProof=pendingProof;state=State.COMPLETE;clear();}
        catch(RuntimeException ignored){failed();}
    }
    synchronized void bodyCancelled(){
        if(sdkOwner&&state==State.WAITING_SDK&&pendingProof!=null)return;
        if(sdkOwner&&state==State.TERMINAL_SEEN&&sdkTerminalConsumed){
            pendingProof=ReasoningCapture.RawEndProof.PROVIDER_PROTOCOL_WITH_SDK_COMPLETE;state=State.WAITING_SDK;clear();if(sdkSuccess)publishComplete();return;
        }
        cancelled();
    }
    synchronized void bodyClosed(){
        if(state==State.WAITING_SDK&&pendingProof==ReasoningCapture.RawEndProof.PROVIDER_HTTP_BODY_COMPLETE)return;
        cancelled();
    }
    @Override public synchronized void sdkTerminalConsumed(){if(sdkOwner&&state==State.TERMINAL_SEEN)sdkTerminalConsumed=true;}
    @Override public synchronized void sdkSucceeded(){
        if(!sdkOwner||state==State.COMPLETE||state==State.FAILED||state==State.CANCELLED)return;
        sdkSuccess=true;
        if(state==State.WAITING_SDK&&pendingProof!=null){publishComplete();return;}
        if(state==State.TERMINAL_SEEN&&sdkTerminalConsumed){pendingProof=ReasoningCapture.RawEndProof.PROVIDER_PROTOCOL_WITH_SDK_COMPLETE;publishComplete();return;}
        // Normal SDK return is not by itself a source end proof; do not leave an unproven source open.
        failed();
    }
    @Override public synchronized void sdkFailed(){failed();}
    @Override public synchronized void sdkCancelled(){cancelled();}
    synchronized ReasoningCapture.RawEndProof completionProof(){return completionProof;}
    synchronized void failed(){
        if(state==State.COMPLETE||state==State.FAILED||state==State.CANCELLED)return;
        state=State.FAILED;clear();try{lease.failed();}catch(RuntimeException ignored){}
    }
    synchronized void cancelled(){
        if(state==State.COMPLETE||state==State.FAILED||state==State.CANCELLED)return;
        state=State.CANCELLED;clear();try{lease.cancelled();}catch(RuntimeException ignored){}
    }
    synchronized State state(){return state;}
    private void clear(){Arrays.fill(line,(byte)0);Arrays.fill(frame,(byte)0);lineLength=0;frameLength=0;}
    private static boolean scalar(String s){for(int i=0;i<s.length();i++){char c=s.charAt(i);if(Character.isHighSurrogate(c)){if(++i==s.length()||!Character.isLowSurrogate(s.charAt(i)))return false;}else if(Character.isLowSurrogate(c))return false;}return true;}
}
