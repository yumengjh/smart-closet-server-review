package com.smartcloset.intake;
import java.nio.file.*;
import java.util.*;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import com.smartcloset.security.ClosetAccountService;
import com.smartcloset.processing.*;
import com.smartcloset.image.*;
import com.smartcloset.generation.*;
import com.smartcloset.recognition.Recognition;
import com.smartcloset.workflow.Workflow;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Design 快录入柜提速与成图质量 第二期（修订）: a framed photo that needs tidying is enhanced while it is still being recognised.
 * The executor is paused; the tests do what it does (wait check, claim, quota, execute, outcome) one task at a time, so the order
 * of "early finishes" and "recognition finishes" is fixed and every model call is counted.
 */
@SpringBootTest(properties={"spring.config.import=optional:file:./target/no-secrets.yml","closet.model-path=target/no-model.onnx"}) @DirtiesContext
class QuickIntakeEarlyTest {
 static Path root;static{try{root=Files.createTempDirectory("quick-early-test-");}catch(Exception e){throw new RuntimeException(e);}}
 @DynamicPropertySource static void properties(DynamicPropertyRegistry r){r.add("closet.storage-dir",()->root.toString());}
 @Autowired QuickIntakeService quick;@Autowired ClosetAccountService accounts;@Autowired ProcessingStore store;@Autowired com.smartcloset.workflow.WorkflowFiles files;@Autowired com.smartcloset.workflow.persistence.WorkflowRepository jobs;@Autowired tools.jackson.databind.ObjectMapper json;@Autowired com.smartcloset.garment.GarmentRepository garments;@Autowired com.smartcloset.security.QuotaPolicy quotas;
 @MockitoBean SegmentationService segmentation;
 String owner;GenerationService fake;Object real;final AtomicInteger calls=new AtomicInteger();final List<byte[]> references=new ArrayList<>();final List<byte[]> outputs=new ArrayList<>();final List<String> prompts=new ArrayList<>();volatile String attemptNow;Runnable midFlight;
 static final QuickIntakeService.Hint BOX=new QuickIntakeService.Hint("BOX",.2,.2,.5,.6,"衬衫·白色");

 @BeforeEach void prepare()throws Exception{
  owner="early-"+UUID.randomUUID();accounts.create(owner,"test-password","USER");login(owner);
  store.setConfig(new ProcessingStore.Config(1,1,1,2,1,null,Set.of("CPU","RECOGNITION","GENERATION")),((Number)store.configView().get("revision")).longValue(),owner);
  when(segmentation.uploadBytes(any(),any(),any(),anyDouble())).thenThrow(ProcessingException.invalid("Injected local failure"));
  real=ReflectionTestUtils.getField(quick,"generation");fake=mock(GenerationService.class);calls.set(0);references.clear();outputs.clear();prompts.clear();midFlight=null;
  when(fake.frozen(any(),any())).thenAnswer(i->{var q=(GenerationService.Request)i.getArgument(0);return new GenerationService.Prepared(q.provider(),q.model(),q.prompt(),q.parameters(),GenerationProperties.Protocol.OPENAI_IMAGES);});
  when(fake.generate(any(),any())).thenAnswer(i->{int n=calls.incrementAndGet();prompts.add(((GenerationService.Prepared)i.getArgument(0)).prompt());references.add(i.getArgument(1));store.dispatched(attemptNow);var png=generated(n);outputs.add(png);if(midFlight!=null)midFlight.run();return new GenerationService.Output(png,"fixture-gen","fixture-model",GenerationProperties.Protocol.OPENAI_IMAGES,null,"req-"+n);});
  ReflectionTestUtils.setField(quick,"generation",fake);ReflectionTestUtils.setField(quick,"earlyEnhance",true);
 }
 @AfterEach void clear(){ReflectionTestUtils.setField(quick,"generation",real);ReflectionTestUtils.setField(quick,"earlyEnhance",true);ReflectionTestUtils.setField(quick,"imageV2",true);SecurityContextHolder.clearContext();}
 void login(String name){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(name,null,java.util.List.of(new SimpleGrantedAuthority("ROLE_USER"))));}
 byte[] photo()throws Exception{var image=new BufferedImage(80,100,BufferedImage.TYPE_INT_RGB);var g=image.createGraphics();g.setColor(Color.BLUE);g.fillRect(0,0,80,100);g.dispose();var out=new ByteArrayOutputStream();ImageIO.write(image,"png",out);return out.toByteArray();}
 /** A transparent-edged picture that passes the sticker step's check; a different size per call so each answer can be told apart. */
 byte[] generated(int n)throws Exception{var image=new BufferedImage(100,100,BufferedImage.TYPE_INT_ARGB);var g=image.createGraphics();g.setColor(Color.BLUE);g.fillRect(20,20,50+n,60);g.dispose();var out=new ByteArrayOutputStream();ImageIO.write(image,"png",out);return com.smartcloset.generation.AigcLabel.embed(out.toByteArray(),com.smartcloset.generation.AigcLabel.newLabel("fixture","image"));}

 /** A v2 intake whose enhancement is frozen on a (fake) provider, with segmentation already done by the local fallback. */
 UUID segmented(QuickIntakeService.Hint hint)throws Exception{
  var id=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,hint,false),photo()).intakeId();
  store.db().update("UPDATE quick_intake SET generation_json=?,generation_revision='r1' WHERE id=?",json.writeValueAsString(new GenerationService.Prepared("fixture-gen","fixture-model","prompt",Map.of(),GenerationProperties.Protocol.OPENAI_IMAGES)),id.toString());
  quick.execute(fixture(id,0,"CPU"));return id;
 }
 ProcessingStore.Task fixture(UUID id,int stage,String pool){return new ProcessingStore.Task("fixture","fixture",owner,"QUICK",id.toString(),stage,pool,null,20,"RUNNING",0,0,null,null);}
 /** The queue row of a stage, created the way the scheduler would (the early one is made by segmentation itself). */
 ProcessingStore.Task row(UUID id,int stage){var ids=store.db().query("SELECT id FROM execution_task WHERE business_id=? AND stage=?",(r,n)->r.getString(1),id.toString(),stage);if(ids.isEmpty())return null;return store.get(ids.getFirst());}
 ProcessingStore.Task queued(UUID id,int stage,String pool){store.enqueue("QUICK",id.toString(),stage,owner,pool,null,20);return row(id,stage);}
 /** What ProcessingExecutor does for one due task; false when the task only waits. */
 boolean drive(ProcessingStore.Task t)throws Exception{
  t=store.get(t.id());if(quick.waitReason(t)!=null)return false;
  String token=store.claim(t);assertNotNull(token);int units=quick.quotaUnits(t);attemptNow=store.attempt(t,units);assertNotNull(attemptNow);
  try{quick.execute(t);store.finishAttempt(attemptNow,"SUCCEEDED",null);store.outcome(t,token,"SUCCEEDED",null);}catch(Exception e){store.finishAttempt(attemptNow,"FAILED",e.getMessage());store.outcome(t,token,"FAILED",e.getMessage());throw e;}
  return true;
 }
 /** Recognition's answer, as it is once published: its target box, and the model's quality verdict. */
 void recognized(UUID id,Recognition.Bounds bounds,boolean needs,Recognition.Assessment assessment){
  var job=jobs.get(id);var steps=new ArrayList<>(job.steps());var meta=new Recognition.Result(assessment,Map.of(),java.util.List.of(),new Recognition.Target("白衬衫",false,bounds));
  steps.set(1,new Workflow.StepResult(1,steps.get(1).type(),Workflow.Status.SUCCEEDED,null,null,job.inputUrl(),null,null,null,null,null,meta,null));
  jobs.save(new Workflow.Job(job.id(),job.fingerprint(),Workflow.Status.RUNNING,job.createdAt(),job.updatedAt(),job.request(),job.inputUrl(),job.outputUrl(),false,steps,null),null);
  store.db().update("UPDATE quick_intake SET quality_json=? WHERE id=?","{\"needsEnhancement\":"+needs+"}",id.toString());
 }
 int used(){return store.db().queryForObject("SELECT COALESCE(SUM(used),0) FROM ai_daily_quota WHERE owner_username=?",Integer.class,owner);}
 String status(ProcessingStore.Task t){return store.get(t.id()).status();}
 Workflow.Status step(UUID id,int i){return jobs.get(id).steps().get(i).status();}
 boolean journal(UUID id)throws Exception{return files.dataExists(id,QuickIntakeService.EARLY_JOURNAL);}

 @Test void aFramedPhotoThatNeedsTidyingStartsAnEarlySideTaskThatIsNotAStepAndDoesNotHoldTheJob()throws Exception{
  var id=segmented(BOX);var early=row(id,QuickIntakeService.EARLY);
  assertNotNull(early);assertEquals("QUEUED",early.status());assertEquals("GENERATION",early.pool());assertEquals("QUICK:"+id+":"+QuickIntakeService.EARLY,early.businessKey());
  assertTrue(files.dataExists(id,QuickIntakeService.EARLY_PLAN));assertEquals(4,jobs.get(id).steps().size(),"no new step");
  assertTrue(jobs.get(id).steps().stream().allMatch(s->s.status()!=Workflow.Status.RUNNING));
  assertTrue(quick.candidates().stream().anyMatch(c->c.businessId().equals(id.toString())&&c.stage()==1),"the waiting side task does not keep recognition from being scheduled");
  assertEquals(0,calls.get(),"planning sends nothing");assertEquals(0,used());
 }

 @Test void earlyFinishesBeforeRecognitionAndIsAdoptedWithOneCallAndOneUnit()throws Exception{
  var id=segmented(BOX);var early=row(id,QuickIntakeService.EARLY);
  assertTrue(drive(early));assertEquals(1,calls.get());assertTrue(journal(id));assertEquals(1,used());
  assertEquals(Workflow.Status.SKIPPED,step(id,0),"the side task never touches the steps");assertEquals(Workflow.Status.PENDING,step(id,2));
  recognized(id,new Recognition.Bounds(.22,.2,.5,.6),true,Recognition.Assessment.READY);
  var g=queued(id,2,"GENERATION");assertNull(quick.waitReason(g));assertEquals(0,quick.quotaUnits(g),"taking the early picture is not charged again");
  assertTrue(drive(g));
  assertEquals(1,calls.get(),"no second model call");assertEquals(1,used(),"one generation unit for the whole photo");
  assertEquals(Workflow.Status.SUCCEEDED,step(id,2));var pending=jobs.assetByFile(id,"step-2.png");assertEquals("AI_PENDING",pending.kind);assertArrayEquals(outputs.getFirst(),files.readVerified(pending));
  assertArrayEquals(outputs.getFirst(),json.readValue(files.dataRead(id,"quick-generation.json"),GenerationService.Output.class).png(),"the known-result journal carries it");
  quick.execute(fixture(id,3,"CPU"));var shown=jobs.assetByFile(id,"step-3.png");assertEquals("AI_ENHANCED",shown.kind);assertEquals(UUID.fromString(shown.id),garments.get(quick.get(id).garmentId()).displayAssetId());
  assertEquals(Workflow.Status.SUCCEEDED,jobs.get(id).status());
 }

 @Test void recognitionFinishesBeforeEarlyThenEnhancementWaitsWithoutSendingAndAdoptsWhenItArrives()throws Exception{
  var id=segmented(BOX);var early=row(id,QuickIntakeService.EARLY);
  recognized(id,new Recognition.Bounds(.2,.2,.5,.6),true,Recognition.Assessment.READY);
  var g=queued(id,2,"GENERATION");
  assertEquals("等待提前整理完成",quick.waitReason(g),"queued early task");assertFalse(drive(g));
  store.db().update("UPDATE execution_task SET status='RUNNING' WHERE id=?",early.id());assertNotNull(quick.waitReason(g),"running early task");assertFalse(drive(g));
  assertEquals(0,calls.get());assertEquals(0,used());assertEquals(Workflow.Status.PENDING,step(id,2));
  store.db().update("UPDATE execution_task SET status='QUEUED' WHERE id=?",early.id());assertTrue(drive(early));
  assertNull(quick.waitReason(g));assertTrue(drive(g));
  assertEquals(1,calls.get());assertEquals(1,used());assertEquals(Workflow.Status.SUCCEEDED,step(id,2));assertArrayEquals(outputs.getFirst(),files.readVerified(jobs.assetByFile(id,"step-2.png")));
 }

 @Test void whenRecognitionSaysNoEnhancementIsNeededAnEarlyPictureIsStillTakenAndHandedToTheStickerStep()throws Exception{
  var id=segmented(BOX);assertTrue(drive(row(id,QuickIntakeService.EARLY)));
  recognized(id,new Recognition.Bounds(.2,.2,.5,.6),false,Recognition.Assessment.READY);
  var g=queued(id,2,"GENERATION");assertTrue(drive(g));
  assertEquals(1,calls.get());assertEquals(Workflow.Status.SUCCEEDED,step(id,2),"the generation step is not skipped");
  quick.execute(fixture(id,3,"CPU"));assertEquals("AI_ENHANCED",jobs.assetByFile(id,"step-3.png").kind);
 }

 @Test void aBoxRecognitionDisagreesWithDiscardsTheEarlyPictureAndEnhancesNormally()throws Exception{
  var id=segmented(BOX);assertTrue(drive(row(id,QuickIntakeService.EARLY)));
  recognized(id,new Recognition.Bounds(.6,.02,.3,.3),true,Recognition.Assessment.READY);
  var g=queued(id,2,"GENERATION");assertNull(quick.waitReason(g));assertEquals(1,quick.quotaUnits(g),"a normal call is charged");
  assertTrue(drive(g));
  assertEquals(2,calls.get(),"the early call is lost, the normal one is made");assertEquals(2,used(),"the early unit is not refunded");
  assertFalse(Arrays.equals(references.get(0),references.get(1)),"the normal call looks at recognition's box");assertTrue(prompts.get(1).contains("白衬衫")||prompts.get(1).contains("description"),"and says what it found");assertTrue(prompts.get(0).contains("未提供"));
  assertArrayEquals(outputs.get(1),files.readVerified(jobs.assetByFile(id,"step-2.png")));
 }

 @Test void whenRecognitionFindsNoUsableTargetNothingIsAdoptedOrSent()throws Exception{
  // The early picture is already there.
  var done=segmented(BOX);assertTrue(drive(row(done,QuickIntakeService.EARLY)));recognized(done,null,false,Recognition.Assessment.MULTIPLE_GARMENTS);
  ReflectionTestUtils.invokeMethod(quick,"skipAfter",done,2,"无法识别主视衣物，请检查或重做。");
  assertEquals(Workflow.Status.SKIPPED,step(done,2));assertEquals(Workflow.Status.SKIPPED,step(done,3));assertNull(jobs.assetByFile(done,"step-2.png"),"the early picture is not published");assertEquals(1,calls.get());
  // Not yet sent: the side task is withdrawn.
  var waiting=segmented(BOX);var early=row(waiting,QuickIntakeService.EARLY);recognized(waiting,null,false,Recognition.Assessment.NO_GARMENT);
  ReflectionTestUtils.invokeMethod(quick,"skipAfter",waiting,2,"无法识别主视衣物，请检查或重做。");
  assertEquals("CANCELLED",status(early));assertEquals(1,calls.get(),"no extra call");
 }

 @Test void withOnlyOneUnitLeftTodayNoEarlyTaskIsMade()throws Exception{
  store.db().update("INSERT INTO ai_daily_quota VALUES(?,?,?)",owner,java.sql.Date.valueOf(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))),quotas.imageDailyLimit(owner)-1);
  var id=segmented(BOX);assertNull(row(id,QuickIntakeService.EARLY));assertFalse(files.dataExists(id,QuickIntakeService.EARLY_PLAN));
 }

 @Test void cancellingDropsAnUnsentEarlyTaskAndAReturningPictureIsOnlyJournaled()throws Exception{
  var pending=segmented(BOX);var early=row(pending,QuickIntakeService.EARLY);
  quick.cancel(fixture(pending,0,"CPU"));assertEquals("CANCELLED",status(early));assertEquals(Workflow.Status.CANCELLED,jobs.get(pending).status());assertEquals(0,calls.get());
  // Already sent when the job is cancelled: the answer comes back, is kept in the private journal and nothing adopts it.
  var sent=segmented(BOX);var running=row(sent,QuickIntakeService.EARLY);midFlight=()->quick.cancel(fixture(sent,0,"CPU"));
  assertTrue(drive(running));assertTrue(journal(sent));assertEquals(1,calls.get());assertEquals(Workflow.Status.CANCELLED,jobs.get(sent).status());
  var g=queued(sent,2,"GENERATION");drive(g);assertEquals(1,calls.get(),"a cancelled job sends nothing more");assertNull(jobs.assetByFile(sent,"step-2.png"));
  // A trashed garment: the same.
  var trashed=segmented(BOX);var t=row(trashed,QuickIntakeService.EARLY);store.db().update("UPDATE garment SET closet_status='TRASHED' WHERE id=?",quick.get(trashed).garmentId().toString());
  assertTrue(drive(t));assertEquals(1,calls.get(),"a trashed garment's early task sends nothing");assertFalse(journal(trashed));
 }

 @Test void aRestartLeavesSentEarlyTasksUnknownAndTheEnhancementThenRunsAsBefore()throws Exception{
  var id=segmented(BOX);var early=row(id,QuickIntakeService.EARLY);
  String token=store.claim(early);assertNotNull(token);var attempt=store.attempt(early,1);store.dispatched(attempt);store.recover();
  assertEquals("UNKNOWN",status(early),"sent without a journal: not sent again");assertFalse(journal(id));assertEquals(1,used());
  recognized(id,new Recognition.Bounds(.2,.2,.5,.6),true,Recognition.Assessment.READY);
  var g=queued(id,2,"GENERATION");assertNull(quick.waitReason(g));assertEquals(1,quick.quotaUnits(g));assertTrue(drive(g));
  assertEquals(1,calls.get());assertEquals(2,used());assertEquals(Workflow.Status.SUCCEEDED,step(id,2));
  // A journal that was written just before the restart is taken even though the task row says UNKNOWN.
  var kept=segmented(BOX);var keptRow=row(kept,QuickIntakeService.EARLY);assertTrue(drive(keptRow));store.db().update("UPDATE execution_task SET status='UNKNOWN' WHERE id=?",keptRow.id());
  recognized(kept,new Recognition.Bounds(.2,.2,.5,.6),true,Recognition.Assessment.READY);var g2=queued(kept,2,"GENERATION");assertEquals(0,quick.quotaUnits(g2));
 }

 @Test void withoutARealBoxOrWithTheSwitchOffOrOnAFrozenV1JobBehaviourIsThatOfPhaseOne()throws Exception{
  var none=segmented(null);var point=segmented(new QuickIntakeService.Hint("POINT",.5,.5,null,null));var inferred=segmented(new QuickIntakeService.Hint("BOX",.05,.05,.9,.9,"衬衫·白色",Boolean.TRUE));
  ReflectionTestUtils.setField(quick,"imageV2",false);var v1=segmented(BOX);ReflectionTestUtils.setField(quick,"imageV2",true);
  ReflectionTestUtils.setField(quick,"earlyEnhance",false);var off=segmented(BOX);ReflectionTestUtils.setField(quick,"earlyEnhance",true);
  for(var id:List.of(none,point,inferred,v1,off)){assertNull(row(id,QuickIntakeService.EARLY),id.toString());assertFalse(files.dataExists(id,QuickIntakeService.EARLY_PLAN));}
  // Phase one: recognition's box, one call, one unit, no waiting.
  recognized(off,new Recognition.Bounds(.2,.2,.5,.6),true,Recognition.Assessment.READY);var g=queued(off,2,"GENERATION");assertNull(quick.waitReason(g));assertEquals(1,quick.quotaUnits(g));assertTrue(drive(g));assertEquals(1,calls.get());assertEquals(1,used());
 }

 @Test void theInferredFlagStaysOutOfTheUploadFingerprintAndOutOfTheModelPrompts()throws Exception{
  byte[] source=photo();var plain=new QuickIntakeService.Hint("BOX",.05,.05,.9,.9,"衬衫·白色");var made=new QuickIntakeService.Hint("BOX",.05,.05,.9,.9,"衬衫·白色",Boolean.TRUE);
  var a=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("BASE_READY",null,plain,false),source).intakeId();var b=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("BASE_READY",null,made,false),source).intakeId();
  String fa=store.db().queryForObject("SELECT fingerprint FROM quick_intake WHERE id=?",String.class,a.toString()),fb=store.db().queryForObject("SELECT fingerprint FROM quick_intake WHERE id=?",String.class,b.toString());
  assertEquals(fa,fb,"a retry of an earlier upload still matches");
  assertFalse(store.db().queryForObject("SELECT hint_json FROM quick_intake WHERE id=?",String.class,a.toString()).contains("inferred"));assertTrue(store.db().queryForObject("SELECT hint_json FROM quick_intake WHERE id=?",String.class,b.toString()).contains("\"inferred\":true"));
  var mapper=new tools.jackson.databind.ObjectMapper();assertEquals(mapper.writeValueAsString(plain),mapper.writeValueAsString(made.plain()));
 }
}
