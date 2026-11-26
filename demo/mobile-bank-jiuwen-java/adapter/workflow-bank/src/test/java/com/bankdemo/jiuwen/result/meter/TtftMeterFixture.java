package com.bankdemo.jiuwen.result.meter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.data.*;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.resources.Resource;
import java.time.Duration;
import java.util.Collection;
/** In-process exporter only; never starts a collector or sends an observation HTTP request. */
public final class TtftMeterFixture {
 public static GenAiModelMeter create(){return new GenAiModelMeter(new OwnedSdkNativeMeterSource(new MetricExporter(){
  public AggregationTemporality getAggregationTemporality(InstrumentType t){return AggregationTemporality.CUMULATIVE;}
  public CompletableResultCode export(Collection<MetricData> d){return CompletableResultCode.ofSuccess();}
  public CompletableResultCode flush(){return CompletableResultCode.ofSuccess();}
  public CompletableResultCode shutdown(){return CompletableResultCode.ofSuccess();}
 },Resource.empty(),Duration.ofHours(1),Duration.ofHours(1),System::nanoTime,GenAiModelMeter.SCOPE));}
}
