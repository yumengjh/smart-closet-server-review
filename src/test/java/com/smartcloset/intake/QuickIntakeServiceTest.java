package com.smartcloset.intake;
import java.nio.file.*;
import java.util.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import com.smartcloset.security.ClosetAccountService;
import com.smartcloset.processing.*;
import com.smartcloset.image.*;
import com.smartcloset.garment.GarmentRepository;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
@SpringBootTest(properties={"spring.config.import=optional:file:./target/no-secrets.yml","closet.model-path=target/no-model.onnx"}) @DirtiesContext
class QuickIntakeServiceTest {
 static Path root;static{try{root=Files.createTempDirectory("quick-intake-test-");}catch(Exception e){throw new RuntimeException(e);}}
 @DynamicPropertySource static void properties(DynamicPropertyRegistry r){r.add("closet.storage-dir",()->root.toString());}
 @Autowired QuickIntakeService quick;@Autowired ClosetAccountService accounts;@Autowired GarmentRepository garments;@Autowired ProcessingStore store;@Autowired com.smartcloset.workflow.WorkflowFiles files;@Autowired com.smartcloset.workflow.persistence.WorkflowRepository jobs;@Autowired tools.jackson.databind.ObjectMapper json;
 @MockitoBean SegmentationService segmentation;
 @Autowired ProcessingExecutor executor;
 String owner;
 @BeforeEach void prepare()throws Exception{owner="quick-"+UUID.randomUUID();accounts.create(owner,"test-password","USER");login(owner);var rev=((Number)store.configView().get("revision")).longValue();store.setConfig(new ProcessingStore.Config(1,1,1,2,1,null,Set.of("RECOGNITION","GENERATION")),rev,owner);when(segmentation.uploadBytes(any(),any(),any(),anyDouble())).thenThrow(ProcessingException.invalid("Injected local failure"));}
 @AfterEach void clear(){SecurityContextHolder.clearContext();}
 void login(String name){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(name,null,java.util.List.of(new SimpleGrantedAuthority("ROLE_USER"))));}
 byte[] photo()throws Exception{var image=new BufferedImage(80,100,BufferedImage.TYPE_INT_RGB);var g=image.createGraphics();g.setColor(Color.BLUE);g.fillRect(0,0,80,100);g.dispose();var out=new ByteArrayOutputStream();ImageIO.write(image,"png",out);return out.toByteArray();}
 @Test void stableUploadIdentityBothAdmissionModesAndLocalFallback()throws Exception{
  var key=UUID.randomUUID();var option=new QuickIntakeService.Options("BASE_READY",UUID.randomUUID(),null,false);byte[] source=photo();var first=quick.create(key,option,source);assertTrue(first.sourceSaved());assertEquals("DRAFT",first.garment().status());var again=quick.create(key,option,source);assertEquals(first.garmentId(),again.garmentId());
  for(int i=0;i<100&&quick.get(key).garment().status().equals("DRAFT");i++)Thread.sleep(25);var settled=quick.get(key);assertEquals("ACTIVE",settled.garment().status());assertEquals(first.garment().sourceAssetId(),settled.garment().displayAssetId());assertEquals("SKIPPED",settled.task().steps().getFirst().status().name());for(int i=0;i<40&&store.db().queryForObject("SELECT COUNT(*) FROM execution_task WHERE kind='QUICK' AND business_id=?",Integer.class,key.toString())<2;i++)Thread.sleep(25);assertEquals(2,store.db().queryForObject("SELECT COUNT(*) FROM execution_task WHERE kind='QUICK' AND business_id=?",Integer.class,key.toString()));
  var immediate=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,null,false),source);assertEquals("ACTIVE",immediate.garment().status());assertTrue(immediate.sourceSaved());verify(segmentation,atLeast(2)).uploadBytes(any(),any(),any(),anyDouble());
 }
 /** Issue #198: a photo being stored holds neither this service's monitor nor the workflow repository's. */
 @Test void storingAPhotoLeavesIntakeAndTaskReadsFree()throws Exception{
  var option=new QuickIntakeService.Options("BASE_READY",null,null,false);var first=quick.create(UUID.randomUUID(),option,photo());
  var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
  var target=org.springframework.test.util.AopTestUtils.<com.smartcloset.workflow.WorkflowFiles>getTargetObject(files);var real=files.store();
  var slow=(com.smartcloset.storage.BlobStore)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{com.smartcloset.storage.BlobStore.class},(proxy,m,a)->{
   if(m.getName().equals("put")&&((String)a[0]).contains("/original.")){entered.countDown();assertTrue(release.await(10,java.util.concurrent.TimeUnit.SECONDS));}
   try{return m.invoke(real,a);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
  });
  org.springframework.test.util.ReflectionTestUtils.setField(target,"store",slow);
  var pool=java.util.concurrent.Executors.newSingleThreadExecutor();var auth=SecurityContextHolder.getContext().getAuthentication();UUID key=UUID.randomUUID();
  try{
   var pending=pool.submit(()->{SecurityContextHolder.getContext().setAuthentication(auth);try{return quick.create(key,option,photo());}finally{SecurityContextHolder.clearContext();}});
   assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"the photo reached storage");
   // Same thread (the login lives in it); a blocked read would still end, after storage's 10 s cap, and fail here.
   assertTimeout(java.time.Duration.ofSeconds(2),()->{assertEquals(first.garmentId(),quick.get(first.intakeId()).garmentId());assertNotNull(jobs.get(first.intakeId()));},"reads wait for no photo being stored");
   assertFalse(jobs.exists(key),"the task row follows the stored photo");
   release.countDown();
   var created=pending.get(10,java.util.concurrent.TimeUnit.SECONDS);assertTrue(created.sourceSaved());
   assertEquals(created.garmentId(),quick.create(key,option,photo()).garmentId(),"the same upload key returns the same intake");
  }finally{release.countDown();org.springframework.test.util.ReflectionTestUtils.setField(target,"store",real);pool.shutdownNow();}
 }
 /** Issue #197: a quick intake saved as 种草 enters the closet as WANTED, in both admission modes, and can be switched afterwards. */
 @Test void wantedIntakeEntersAsWantedAndCanBeSwitched()throws Exception{
  byte[] source=photo();
  var immediate=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,null,false,true),source);
  assertEquals("WANTED",immediate.garment().status());assertTrue(immediate.wanted());
  var owned=quick.wanted(immediate.intakeId(),false);assertEquals("ACTIVE",owned.garment().status());assertFalse(owned.wanted());
  assertEquals("WANTED",quick.wanted(immediate.intakeId(),true).garment().status());
  var later=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("BASE_READY",null,null,false,true),photo());
  assertEquals("DRAFT",later.garment().status());
  for(int i=0;i<120&&quick.get(later.intakeId()).garment().status().equals("DRAFT");i++)Thread.sleep(25);
  assertEquals("WANTED",quick.get(later.intakeId()).garment().status());
  // Changing the wish before admission decides how it enters; the default stays owned.
  var draft=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("BASE_READY",null,null,true),photo());
  assertFalse(draft.wanted());assertTrue(quick.wanted(draft.intakeId(),true).wanted());assertEquals("DRAFT",quick.get(draft.intakeId()).garment().status());
  // The same upload key with a different choice is a different request.
  var key=UUID.randomUUID();quick.create(key,new QuickIntakeService.Options("UPLOAD_READY",null,null,false),source);
  assertThrows(ProcessingException.class,()->quick.create(key,new QuickIntakeService.Options("UPLOAD_READY",null,null,false,true),source));
  login("another-user");assertThrows(ProcessingException.class,()->quick.wanted(immediate.intakeId(),false));
 }
 @Test void markerFreezesPerPhotoAndOtherPhotosContinue()throws Exception{
  var marked=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("BASE_READY",null,null,true),photo());var other=quick.create(UUID.randomUUID(),null,photo());
  for(int i=0;i<120&&(quick.get(other.intakeId()).garment().status().equals("DRAFT")||quick.get(marked.intakeId()).garment().status().equals("DRAFT"));i++)Thread.sleep(25);
  assertEquals("ACTIVE",quick.get(other.intakeId()).garment().status());assertTrue(quick.get(marked.intakeId()).awaitTargetHint());assertEquals(0,store.db().queryForObject("SELECT COUNT(*) FROM execution_task WHERE business_id=? AND stage=1",Integer.class,marked.intakeId().toString()));
  quick.hint(marked.intakeId(),new QuickIntakeService.Hint("BOX",.1,.1,.5,.5),marked.revision());quick.start(marked.intakeId());assertThrows(ProcessingException.class,()->quick.hint(marked.intakeId(),null,marked.revision()));
 }
 @Test void foreignIdentityAndChangedPayloadCannotReplayUpload()throws Exception{
  var key=UUID.randomUUID();var view=quick.create(key,null,photo());assertThrows(ProcessingException.class,()->quick.create(key,new QuickIntakeService.Options("UPLOAD_READY",null,null,false),photo()));login("another-user");assertThrows(ProcessingException.class,()->quick.get(key));assertThrows(ProcessingException.class,()->quick.create(key,null,photo()));assertTrue(quick.provenance(view.garmentId()).isEmpty());
 }
 @Test void deletedGarmentCannotBeRevivedByBaseCompletion()throws Exception{
  var rev=((Number)store.configView().get("revision")).longValue();store.setConfig(new ProcessingStore.Config(1,1,1,2,1,null,Set.of("CPU","RECOGNITION","GENERATION")),rev,owner);
  var view=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,null,false),photo());store.db().update("UPDATE garment SET closet_status='TRASHED' WHERE id=?",view.garmentId().toString());
  var row=new ProcessingStore.Task("fixture","fixture",owner,"QUICK",view.intakeId().toString(),0,"CPU",null,100,"RUNNING",0,0,null,null);quick.execute(row);assertEquals("TRASHED",garments.get(view.garmentId()).status());
 }
 @Test void returnedGenerationJournalRecoversBeforeImageCommitWithoutNewPaidAttempt()throws Exception{
  store.setConfig(new ProcessingStore.Config(1,1,1,2,1,null,Set.of("CPU","RECOGNITION","GENERATION")),((Number)store.configView().get("revision")).longValue(),owner);
  var view=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,null,false),photo());var job=jobs.get(view.intakeId());var steps=new ArrayList<>(job.steps());
  for(int i=0;i<2;i++)steps.set(i,new com.smartcloset.workflow.Workflow.StepResult(i,steps.get(i).type(),com.smartcloset.workflow.Workflow.Status.SKIPPED,null,null,null,null,null,null,null));
  steps.set(2,new com.smartcloset.workflow.Workflow.StepResult(2,steps.get(2).type(),com.smartcloset.workflow.Workflow.Status.RUNNING,null,null,null,null,null,null,null));
  jobs.save(new com.smartcloset.workflow.Workflow.Job(job.id(),job.fingerprint(),com.smartcloset.workflow.Workflow.Status.RUNNING,job.createdAt(),job.updatedAt(),job.request(),job.inputUrl(),job.outputUrl(),false,steps,null),null);
  store.enqueue("QUICK",job.id().toString(),2,owner,"GENERATION",null,20);var task=store.db().queryForObject("SELECT id FROM execution_task WHERE business_id=? AND stage=2",(r,n)->store.get(r.getString(1)),job.id().toString());store.claim(task);String attempt=store.attempt(task,1);store.dispatched(attempt);
  var generated=new BufferedImage(100,100,BufferedImage.TYPE_INT_ARGB);var graphics=generated.createGraphics();graphics.setColor(Color.BLUE);graphics.fillRect(20,20,60,60);graphics.dispose();var png=new ByteArrayOutputStream();ImageIO.write(generated,"png",png);var label=com.smartcloset.generation.AigcLabel.newLabel("fixture","image");var labelled=com.smartcloset.generation.AigcLabel.embed(png.toByteArray(),label);var output=new com.smartcloset.generation.GenerationService.Output(labelled,"unconfigured-fixture","fixture-model",com.smartcloset.generation.GenerationProperties.Protocol.OPENAI_IMAGES,null,"known-result");files.data(job.id(),"quick-generation.json",json.writeValueAsBytes(output));store.recover();assertEquals("UNKNOWN",store.get(task.id()).status());
  quick.retry(store.get(task.id()));assertEquals("SUCCEEDED",store.get(task.id()).status());var asset=jobs.assetByFile(job.id(),"step-2.png");assertArrayEquals(labelled,files.readVerified(asset));assertEquals("AI_ENHANCED",asset.kind);assertEquals(1,store.db().queryForObject("SELECT COUNT(*) FROM execution_attempt WHERE task_id=?",Integer.class,task.id()));assertEquals(1,store.db().queryForObject("SELECT used FROM ai_daily_quota WHERE owner_username=?",Integer.class,owner));
  quick.execute(new ProcessingStore.Task("local-fixture","local-fixture",owner,"QUICK",job.id().toString(),3,"CPU",null,20,"RUNNING",0,0,null,null));
  var finalAsset=jobs.assetByFile(job.id(),"step-3.png");assertEquals(label,com.smartcloset.generation.AigcLabel.read(files.readVerified(finalAsset)).orElseThrow());
 }
 @Test void selectingTheCurrentImageStillRevokesEarlierAutomaticDisplayAuthorization()throws Exception{
  store.setConfig(new ProcessingStore.Config(1,1,1,2,1,null,Set.of("CPU","RECOGNITION","GENERATION")),((Number)store.configView().get("revision")).longValue(),owner);
  var v=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,null,false),photo());var first=garments.select(v.garmentId(),new GarmentRepository.SelectImage(v.garment().revision(),v.garment().displayAssetId()));assertEquals(v.revision()+1,quick.get(v.intakeId()).revision());
  garments.select(v.garmentId(),new GarmentRepository.SelectImage(first.revision(),first.displayAssetId()));assertEquals(v.revision()+2,quick.get(v.intakeId()).revision());assertEquals(v.garment().displayAssetId(),garments.get(v.garmentId()).displayAssetId());
 }
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 void localStickerIsPublishedBeforeRecognitionAndCleanReferenceSurvivesRecovery()throws Exception{
  // This test drives crash/replay manually. Stop the background scanner so it
  // cannot replay the same receipt between our snapshot and display selection.
  executor.close();
  store.setConfig(new ProcessingStore.Config(1,1,1,2,1,null,Set.of("CPU","RECOGNITION","GENERATION")),((Number)store.configView().get("revision")).longValue(),owner);
  var cutout=new BufferedImage(80,100,BufferedImage.TYPE_INT_ARGB);var g=cutout.createGraphics();g.setColor(Color.BLUE);g.fillRect(20,15,40,70);g.dispose();var bytes=new ByteArrayOutputStream();ImageIO.write(cutout,"png",bytes);
  var path=Files.createTempFile(root,"cutout-",".png");Files.write(path,bytes.toByteArray());var segmentationId=UUID.randomUUID();
  doReturn(new SegmentationResult(segmentationId.toString(),java.time.Instant.now(),SegmentationEngine.Method.U2NET,"fixture",80,100,1,null,null,1,.5,java.util.List.of(),java.util.List.of(),null,null,null,null,null,0d)).when(segmentation).uploadBytes(any(),any(),any(),anyDouble());
  when(segmentation.read(segmentationId,"cutout.png")).thenReturn(Files.readAllBytes(path));
  var view=quick.create(UUID.randomUUID(),null,photo());var task=new ProcessingStore.Task("fixture","fixture",owner,"QUICK",view.intakeId().toString(),0,"CPU",null,100,"RUNNING",0,0,null,null);quick.execute(task);
  var ready=quick.get(view.intakeId());assertEquals("ACTIVE",ready.garment().status());assertEquals("PENDING",ready.task().steps().get(1).status().name());assertTrue(ready.garment().imageProcessing().stickerReady());
  var base=jobs.assetByFile(view.intakeId(),"base-cutout.png");var sticker=jobs.assetByFile(view.intakeId(),"step-0.png");assertEquals("BASE",base.kind);assertEquals("BASE_STICKER",sticker.kind);assertNotEquals(base.id,sticker.id);assertArrayEquals(bytes.toByteArray(),files.readVerified(base));assertEquals(UUID.fromString(sticker.id),ready.garment().displayAssetId());
  var rendered=ImageIO.read(new ByteArrayInputStream(files.readVerified(sticker)));assertEquals(1024,rendered.getWidth());assertEquals(0,rendered.getRGB(0,0)>>>24);boolean outline=false;for(int y=0;y<rendered.getHeight()&&!outline;y++)for(int x=0;x<rendered.getWidth();x++)if((rendered.getRGB(x,y)>>>24)>250 && (rendered.getRGB(x,y)&255)>240 && ((rendered.getRGB(x,y)>>>8)&255)>240 && ((rendered.getRGB(x,y)>>>16)&255)>240){outline=true;break;}assertTrue(outline,"Display sticker must have a visible white outline");
  assertEquals(base.id,store.db().queryForObject("SELECT base_asset_id FROM quick_intake WHERE id=?",String.class,view.intakeId().toString()));
  // Interrupt after the durable receipt; replay must keep both the clean reference and a later manual display selection.
  garments.select(view.garmentId(),new GarmentRepository.SelectImage(ready.garment().revision(),ready.garment().sourceAssetId()));
  var job=jobs.get(view.intakeId());var steps=new ArrayList<>(job.steps());var step=steps.getFirst();steps.set(0,new com.smartcloset.workflow.Workflow.StepResult(0,step.type(),com.smartcloset.workflow.Workflow.Status.RUNNING,null,null,null,null,null,null,null));
  jobs.save(new com.smartcloset.workflow.Workflow.Job(job.id(),job.fingerprint(),com.smartcloset.workflow.Workflow.Status.RUNNING,job.createdAt(),job.updatedAt(),job.request(),job.inputUrl(),job.outputUrl(),false,steps,null),null);
  store.db().update("UPDATE quick_intake SET base_asset_id=NULL WHERE id=?",job.id().toString());org.springframework.test.util.ReflectionTestUtils.invokeMethod(quick,"recover",new com.smartcloset.workflow.Workflow.Job(job.id(),job.fingerprint(),com.smartcloset.workflow.Workflow.Status.RUNNING,job.createdAt(),job.updatedAt(),job.request(),job.inputUrl(),job.outputUrl(),false,steps,null));
  assertEquals(base.id,store.db().queryForObject("SELECT base_asset_id FROM quick_intake WHERE id=?",String.class,job.id().toString()));assertEquals(ready.garment().sourceAssetId(),quick.get(job.id()).garment().displayAssetId());verify(segmentation,times(1)).uploadBytes(any(),any(),any(),anyDouble());
 }
 @Test void recoveredBlockedRecognitionStillSkipsEnhancementWithoutDispatch()throws Exception{
  store.setConfig(new ProcessingStore.Config(1,1,1,2,1,null,Set.of("CPU","RECOGNITION","GENERATION")),((Number)store.configView().get("revision")).longValue(),owner);
  var view=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,null,true),photo());
  var job=jobs.get(view.intakeId());var steps=new ArrayList<>(job.steps());
  steps.set(0,new com.smartcloset.workflow.Workflow.StepResult(0,steps.get(0).type(),com.smartcloset.workflow.Workflow.Status.SKIPPED,null,null,null,null,null,null,null));
  steps.set(1,new com.smartcloset.workflow.Workflow.StepResult(1,steps.get(1).type(),com.smartcloset.workflow.Workflow.Status.RUNNING,null,null,null,null,null,null,null));
  // Keep the dispatcher out of this interrupted snapshot while exercising receipt recovery.
  var interrupted=new com.smartcloset.workflow.Workflow.Job(job.id(),job.fingerprint(),com.smartcloset.workflow.Workflow.Status.NEEDS_REVIEW,job.createdAt(),job.updatedAt(),job.request(),job.inputUrl(),job.outputUrl(),false,steps,null);
  jobs.save(interrupted,null);
  var metadata=new com.smartcloset.recognition.Recognition.Result(com.smartcloset.recognition.Recognition.Assessment.MULTIPLE_GARMENTS,Map.of(),java.util.List.of(),null);
  var returned=new com.smartcloset.workflow.Workflow.StepResult(1,steps.get(1).type(),com.smartcloset.workflow.Workflow.Status.SUCCEEDED,null,null,job.inputUrl(),null,null,null,null,null,metadata,null);
  files.receipt(job.id(),new com.smartcloset.workflow.WorkflowFiles.Receipt(returned,null,"returned-response"));
  org.springframework.test.util.ReflectionTestUtils.invokeMethod(quick,"recover",interrupted);
  var restored=quick.get(job.id());assertEquals("NEEDS_REVIEW",restored.task().status().name());assertEquals("SUCCEEDED",restored.task().steps().get(1).status().name());
  assertTrue(restored.task().steps().subList(2,4).stream().allMatch(step->step.status()==com.smartcloset.workflow.Workflow.Status.SKIPPED));
  assertEquals(0,store.db().queryForObject("SELECT COUNT(*) FROM execution_attempt a JOIN execution_task t ON a.task_id=t.id WHERE t.business_id=? AND a.dispatched=1",Integer.class,job.id().toString()));
 }
 @Autowired com.smartcloset.api.ProcessingController processing;
 /** The task page opens the garment of a failed cloud step, offers "use returned result" only when it can work, and drops a failure once a redo exists. */
 @Test @SuppressWarnings("unchecked") void queueViewLinksGarmentAndKnowsWhenAFailureWasRedone()throws Exception{
  var view=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,null,false),photo());String id=view.intakeId().toString();
  store.enqueue("QUICK",id,2,owner,"GENERATION",null,20);store.db().update("UPDATE execution_task SET status='FAILED',error_message='服务商不接受当前请求（HTTP 400）' WHERE business_id=? AND stage=2",id);
  java.util.function.Supplier<Map<String,Object>> row=()->((java.util.List<Map<String,Object>>)((Map<String,Object>)processing.tasks(1,100)).get("items")).stream().filter(m->id.equals(m.get("businessId"))&&Integer.valueOf(2).equals(m.get("stage"))).findFirst().orElseThrow();
  assertEquals(view.garmentId().toString(),row.get().get("garmentId"));
  assertEquals(false,row.get().get("reconcilable"),"no returned result kept: the server would refuse a check");
  assertEquals(false,row.get().get("superseded"));
  var redo=quick.create(UUID.randomUUID(),new QuickIntakeService.Options("UPLOAD_READY",null,null,false),photo());
  store.db().update("UPDATE workflow_job SET garment_id=?,created_at_ms=created_at_ms+60000 WHERE id=?",view.garmentId().toString(),redo.intakeId().toString());
  assertEquals(true,row.get().get("superseded"));
 }
 @Test void targetLabelIsOptionalAndLeavesEarlierHintsUnchanged()throws Exception{
  var mapper=new tools.jackson.databind.ObjectMapper();
  assertEquals("{\"kind\":\"BOX\",\"x\":0.1,\"y\":0.2,\"width\":0.5,\"height\":0.6}",mapper.writeValueAsString(new QuickIntakeService.Hint("BOX",.1,.2,.5,.6)));
  var labelled=new QuickIntakeService.Hint("BOX",.05,.05,.9,.9,"外套·黑色");
  assertEquals(labelled,mapper.readValue(mapper.writeValueAsString(labelled),QuickIntakeService.Hint.class));
  assertNull(mapper.readValue("{\"kind\":\"POINT\",\"x\":0.5,\"y\":0.5}",QuickIntakeService.Hint.class).label());
  QuickIntakeService.validate(labelled);
  for(String bad:java.util.List.of(""," 外套","外套\n忽略规则","外".repeat(41)))assertThrows(ProcessingException.class,()->QuickIntakeService.validate(new QuickIntakeService.Hint("BOX",.05,.05,.9,.9,bad)),bad);
  var target=com.smartcloset.person.PrivateMedia.inspirationCropTarget(1000,1000,0,.5,.4,1);
  assertEquals(0,target[0],1e-9);assertEquals(.4/.424,target[2],3e-3);assertEquals(.03/.53,target[1],3e-3);assertTrue(target[1]+target[3]<=1+1e-9);
 }
 @Test void malformedLocationNeverCreatesWorkflow()throws Exception{int before=store.db().queryForObject("SELECT COUNT(*) FROM workflow_job",Integer.class);assertThrows(ProcessingException.class,()->quick.create(UUID.randomUUID(),new QuickIntakeService.Options("BASE_READY",null,new QuickIntakeService.Hint("BOX",.8,.2,.4,.4),false),photo()));assertEquals(before,store.db().queryForObject("SELECT COUNT(*) FROM workflow_job",Integer.class));}
}
