package com.mobileagent.app.workflow;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.mobileagent.app.i18n.TurnContext;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class EmbeddedPromptLocaleTest {
 @ParameterizedTest @ValueSource(classes={TransferGraphConfig.class,BillQueryGraphConfig.class,WealthFilterGraphConfig.class,WealthInterpretGraphConfig.class,WealthPurchaseGraphConfig.class,RiskAssessmentGraphConfig.class,PortfolioCompareGraphConfig.class})
 void actualEmbeddedExtractorsSelectEnglishWithoutTranslatingTheInput(Class<? extends AbstractGraphConfig> type) {
  var graph=mock(type,CALLS_REAL_METHODS);
  try {
   TurnContext.bindCurrent(new TurnContext.Frozen("extract", "en-US",null));
   var prompt=AbstractGraphConfig.toExtractPrompt(graph.buildExtractPrompt("原始用户事实"), "原始用户事实");
   assertThat(prompt.getSystemMessage().getText()).startsWith("You extract").contains("JSON");
   assertThat(prompt.getUserMessage().getText()).isEqualTo("原始用户事实");
   TurnContext.bindCurrent(new TurnContext.Frozen("extract-cn", "zh-CN",null));
   assertThat(graph.buildExtractPrompt("English input")).startsWith("你是");
  } finally {TurnContext.bindCurrent(null);}
 }
}
