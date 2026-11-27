package com.bankdemo.jiuwen.workflow;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class ProductSpanClockTest {
 @TempDir Path temp;
 @SuppressWarnings("unchecked") void verify(String mode,boolean step)throws Exception{
  var data=ProductSpanClockFixture.run(temp.resolve(mode+(step?"-step":"")),mode,false,step);
  var pairs=(List<Map<String,Object>>)data.get("parentPairs");var events=(List<Map<String,Object>>)data.get("callbackOrder");
  var modelPairs=pairs.stream().filter(x->String.valueOf(x.get("child")).startsWith("product.")).toList();assertEquals(2,modelPairs.size());
  for(var pair:modelPairs){assertEquals(false,pair.get("outsideParentMillis"));assertEquals(true,pair.get("sameTrace"));
   var start=events.stream().filter(x->"START".equals(x.get("event"))&&pair.get("childId").equals(x.get("spanId"))).findFirst().orElseThrow();
   assertEquals(true,start.get("actualParentRecordingAtChildStart"));assertEquals(true,start.get("sameAnchoredClockObjectAsActualParent"));
   long childEnd=((Number)events.stream().filter(x->"END".equals(x.get("event"))&&pair.get("childId").equals(x.get("spanId"))).findFirst().orElseThrow().get("sequence")).longValue();
   long parentEnd=((Number)events.stream().filter(x->"END".equals(x.get("event"))&&pair.get("parentId").equals(x.get("spanId"))).findFirst().orElseThrow().get("sequence")).longValue();assertTrue(childEnd<parentEnd);
  }assertEquals("COMPLETED",data.get("workflowState"));
 }
 @Test void normalCoreProductGraphKeepsModelInsideParent()throws Exception{verify("normal",false);}
 @Test void delayedFutureKeepsModelInsideParent()throws Exception{verify("delayed",false);}
 @Test void failedProviderStillEndsModelBeforeParent()throws Exception{verify("throw",false);}
 @Test void roleBudgetCancellationStillEndsModelBeforeParent()throws Exception{verify("budget",false);}
 @Test void sharedAnchorIgnoresInjectedWallReanchorStep()throws Exception{verify("normal",true);}
}
