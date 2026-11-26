package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.bankdemo.jiuwen.result.meter.TrustedExecution;
import io.opentelemetry.context.Context;
import io.opentelemetry.api.trace.Span;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

/** A wall-clock bound includes Core's synchronous invoke before its CompletionStage exists. */
final class ProductModelCall {
 private ProductModelCall() {}
 private static final ExecutorService CALLS=new ThreadPoolExecutor(0,8,30,TimeUnit.SECONDS,
         new SynchronousQueue<>(),r->{Thread t=new Thread(r,"bank-product-model");t.setDaemon(true);return t;},
         new ThreadPoolExecutor.AbortPolicy());
 static AssistantMessage invoke(Model model,List<BaseMessage> messages,Duration budget) throws Exception {
  if(budget.isNegative()||budget.isZero())throw new IllegalArgumentException("PRODUCT_MODEL_BUDGET_REQUIRED");
  long deadline=System.nanoTime()+budget.toNanos();
  try(var modelCall=WorkflowFirstOutput.bind(Span.current(),model,deadline)) {
  Context context=Context.current();
  var agent=TrustedExecution.currentAgent();
  var upstream=TrustedExecution.currentP05Request();
  var span=Span.fromContext(context).getSpanContext();
  var admitted=upstream!=null&&span.isValid()&&span.getTraceId().equals(upstream.traceId())
          && upstream.sessionId()!=null&&upstream.turnId()!=null&&upstream.requestId()!=null?upstream:null;
  FutureTask<AssistantMessage> task=new FutureTask<>(context.wrap(()->{
   try(AutoCloseable agentBinding=agent==null?()->{}:TrustedExecution.bindAgent(agent);
       var binding=TrustedExecution.bindP05Request(admitted==null
           ?new TrustedExecution.P05RequestContext(null,null,null,null):admitted)) {
    var stage=model.invoke(messages).toCompletableFuture();
    try {
     long remaining=deadline-System.nanoTime();
     if(remaining<=0)throw new TimeoutException("PRODUCT_MODEL_BUDGET_EXPIRED");
     return stage.get(remaining,TimeUnit.NANOSECONDS);
    }finally{if(!stage.isDone())stage.cancel(true);}
   }
  }));
  CALLS.execute(task);
  try {
   long remaining=deadline-System.nanoTime();
   if(remaining<=0)throw new TimeoutException("PRODUCT_MODEL_BUDGET_EXPIRED");
   return task.get(remaining,TimeUnit.NANOSECONDS);
  }catch(ExecutionException failure){
   Throwable cause=failure.getCause();
   while((cause instanceof ExecutionException||cause instanceof CompletionException)&&cause.getCause()!=null)cause=cause.getCause();
   if(cause instanceof Exception original)throw original;
   if(cause instanceof Error original)throw original;
   throw failure;
  }finally{if(!task.isDone())task.cancel(true);}
  }
 }
}
