package com.mobilebank.contract;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
/** Actual product interpreter uses one primary source document; invalid metadata never changes business output. */
public final class KnowledgeEvidence {
 public static final int MAX_REFERENCES=1;
 public static final int MAX_COMPACT_UTF8_BYTES=2048;
 private static final ObjectMapper COMPACT_JSON=new ObjectMapper();
 private static final Set<String> RETRIEVAL=Set.of("HIT","EMPTY","ERROR");
 private static final Set<String> BUSINESS=Set.of("HIT","FALLBACK_HIT","EMPTY","ERROR");
 private static final Set<String> SOURCES=Set.of("RAG_KNOWLEDGE_BASE","PRODUCT_CATALOG","NONE","UNAVAILABLE");
 private static final Set<String> ERROR_TYPES=Set.of("RAG_RETRIEVAL_ERROR","TRANSPORT_ERROR","INTERRUPTED","INVALID_RESPONSE");
 private KnowledgeEvidence(){}
 private static String text(Object v){return v instanceof String s&&s.length()<=MAX_COMPACT_UTF8_BYTES&&s.matches("[A-Za-z0-9_:.\\/-]*")?s:null;}
 private static String member(Object v,Set<String> allowed){String s=text(v);return s!=null&&allowed.contains(s)?s:null;}
 private static boolean present(Object v){return v instanceof String s&&!s.isBlank()&&!Set.of("NONE","UNAVAILABLE","unknown").contains(s);}
 private static boolean errorType(Object v){String s=text(v);return s!=null&&(ERROR_TYPES.contains(s)||s.matches("HTTP_STATUS_[1-5][0-9]{2}"));}
 private static boolean aligned(String retrieval,String business,String origin){
  if("HIT".equals(business))return "HIT".equals(retrieval)&&"RAG_KNOWLEDGE_BASE".equals(origin);
  if("EMPTY".equals(business))return "EMPTY".equals(retrieval)&&"NONE".equals(origin);
  if("ERROR".equals(business))return "ERROR".equals(retrieval)&&"UNAVAILABLE".equals(origin);
  return "FALLBACK_HIT".equals(business)&&!"HIT".equals(retrieval)&&"PRODUCT_CATALOG".equals(origin);
 }
 public static Map<String,Object> project(Map<?,?> source){
  if(source==null||source.isEmpty())return null;
  String retrieval=member(source.get("retrievalOutcome"),RETRIEVAL),business=member(source.get("businessOutcome"),BUSINESS),origin=member(source.get("evidenceSource"),SOURCES),version=text(source.get("knowledgeVersion"));
  boolean error="ERROR".equals(business);
  if(retrieval==null||business==null||origin==null||!aligned(retrieval,business,origin)
    ||!error&&!present(version)||source.get("knowledgeVersion")!=null&&version==null
    ||error&&!errorType(source.get("retrievalErrorType"))||!error&&source.get("retrievalErrorType")!=null)return null;
  boolean positive="HIT".equals(business)||"FALLBACK_HIT".equals(business);
  if(positive&&(!present(origin)||!present(version)))return null;
  Object rawRefs=source.get("references");if(rawRefs!=null&&!(rawRefs instanceof List<?>))return null;
  List<?> input=rawRefs instanceof List<?> list?list:List.of();
  if(input.size()>MAX_REFERENCES||positive&&input.isEmpty()||!positive&&!input.isEmpty())return null;
  List<Map<String,Object>> refs=new ArrayList<>();for(Object value:input){if(!(value instanceof Map<?,?> row))return null;Map<String,Object> ref=new LinkedHashMap<>();for(String key:List.of("documentId","productCode","sourceVersion")){String item=text(row.get(key));if(!present(item))return null;ref.put(key,item);}refs.add(Collections.unmodifiableMap(ref));}
  Map<String,Object> safe=new LinkedHashMap<>();safe.put("retrievalOutcome",retrieval);safe.put("businessOutcome",business);safe.put("knowledgeVersion",version);safe.put("evidenceSource",origin);safe.put("references",Collections.unmodifiableList(refs));if(error)safe.put("retrievalErrorType",text(source.get("retrievalErrorType")));
  try{return COMPACT_JSON.writeValueAsBytes(safe).length<=MAX_COMPACT_UTF8_BYTES?Collections.unmodifiableMap(safe):null;}catch(Exception invalid){return null;}
 }
 public static Map<String,Object> project(Map<?,?> source,String expectedProductCode){Map<String,Object> safe=project(source);if(safe==null)return null;boolean positive="HIT".equals(safe.get("businessOutcome"))||"FALLBACK_HIT".equals(safe.get("businessOutcome"));if(positive&&(expectedProductCode==null||expectedProductCode.isBlank()))return null;if(expectedProductCode==null)return safe;boolean wrong=((List<?>)safe.get("references")).stream().anyMatch(value->!(value instanceof Map<?,?> ref)||!expectedProductCode.equals(ref.get("productCode")));return wrong?null:safe;}
 public static String footnote(Map<?,?> source,boolean english){return footnote(source,english,null);}
 public static String footnote(Map<?,?> source,boolean english,String expectedProductCode){Map<String,Object> safe=project(source,expectedProductCode);if(safe==null||!("HIT".equals(safe.get("businessOutcome"))||"FALLBACK_HIT".equals(safe.get("businessOutcome"))))return "";var ref=(Map<?,?>)((List<?>)safe.get("references")).get(0);boolean fallback="FALLBACK_HIT".equals(safe.get("businessOutcome"));String label=english?(fallback?"Reference (catalog fallback): ":"Reference: "):(fallback?"参考资料（目录回退）：":"参考资料：");return label+safe.get("knowledgeVersion")+" · "+ref.get("documentId")+" · "+ref.get("sourceVersion");}
}
