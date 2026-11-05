package com.smartcloset.api;
import com.smartcloset.processing.*;
import com.smartcloset.security.ClosetIdentity;
import com.smartcloset.image.ProcessingException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@RestController
public class ProcessingController {
 @org.springframework.beans.factory.annotation.Value("${closet.quick-intake-enabled:true}") private boolean quickEnabled;
 @GetMapping("/api/processing/capabilities") public Object capabilities(){return Map.of("quickIntake",quickEnabled);}
 private final ProcessingStore store;private final ProcessingExecutor executor;private final com.smartcloset.intake.QuickIntakeService quick;private final com.smartcloset.security.QuotaPolicy quotas;
 public ProcessingController(ProcessingStore store,ProcessingExecutor executor,com.smartcloset.intake.QuickIntakeService quick,com.smartcloset.security.QuotaPolicy quotas){this.store=store;this.executor=executor;this.quick=quick;this.quotas=quotas;}
 private ProcessingStore.Task own(String id){var task=store.get(id);if(!Objects.equals(task.owner(),ClosetIdentity.username()))throw new ProcessingException(HttpStatus.NOT_FOUND,"TASK_NOT_FOUND","任务不存在。");return task;}
 @GetMapping("/api/processing/tasks") public Object tasks(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="100") int size){
  var tasks=store.list(ClosetIdentity.username(),page,size);
  // Issue #198: the garment of every workflow task and the newest job of every failed one's garment, two queries for the page.
  var ids=tasks.stream().filter(t->Set.of("WORKFLOW","QUICK").contains(t.kind())).map(ProcessingStore.Task::businessId).distinct().toList();
  var jobs=new HashMap<String,Object[]>();
  if(!ids.isEmpty())store.db().query("SELECT id,garment_id,created_at_ms FROM workflow_job WHERE id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+")",
   rs->{jobs.put(rs.getString(1),new Object[]{rs.getString(2),rs.getLong(3)});},ids.toArray());
  var failedGarments=tasks.stream().filter(t->Set.of("FAILED","UNKNOWN").contains(t.status())).map(t->jobs.get(t.businessId())).filter(j->j!=null&&j[0]!=null).map(j->(String)j[0]).distinct().toList();
  var newest=new HashMap<String,Long>();
  if(!failedGarments.isEmpty())store.db().query("SELECT garment_id,MAX(created_at_ms) FROM workflow_job WHERE garment_id IN ("+String.join(",",Collections.nCopies(failedGarments.size(),"?"))+") GROUP BY garment_id",
   rs->{newest.put(rs.getString(1),rs.getLong(2));},failedGarments.toArray());
  return Map.of("items",tasks.stream().map(t->view(t,jobs,newest)).toList());
 }
 /**
  * The user's queue also says which garment a step belongs to (so the page can open it), whether "check returned result"
  * can actually work, and whether a newer job for the same garment already replaced a failed one (then it is history).
  */
 private Map<String,Object> view(ProcessingStore.Task t,Map<String,Object[]> jobs,Map<String,Long> newest){
  var out=new LinkedHashMap<String,Object>();out.put("id",t.id());out.put("kind",t.kind());out.put("businessId",t.businessId());out.put("stage",t.stage());out.put("owner",t.owner());out.put("pool",t.pool());out.put("account",t.account());out.put("status",t.status());out.put("createdAt",t.createdAt());out.put("waitReason",t.waitReason());out.put("error",t.error());
  String garment=null;boolean superseded=false;
  var job=Set.of("WORKFLOW","QUICK").contains(t.kind())?jobs.get(t.businessId()):null;
  if(job!=null&&job[0]!=null){garment=(String)job[0];
   // A job created later for the same garment replaced this failed one (the same as "a newer job exists").
   if(Set.of("FAILED","UNKNOWN").contains(t.status()))superseded=newest.getOrDefault(garment,Long.MIN_VALUE)>(Long)job[1];}
  out.put("garmentId",garment);out.put("superseded",superseded);
  out.put("reconcilable",Set.of("FAILED","UNKNOWN").contains(t.status())&&(t.pool().equals("CPU")||quick.canReconcileResult(t)));
  return out;
 }
 @GetMapping("/api/processing/tasks/{id}") public Object task(@PathVariable String id){var task=own(id);return Map.of("task",task,"attempts",store.db().queryForList("SELECT attempt_no,status,dispatched,quota_date,quota_units,started_at_ms,finished_at_ms,usage_json,error_message FROM execution_attempt WHERE task_id=? ORDER BY attempt_no",id),"input",store.db().queryForList("SELECT dependency_key,input_version FROM execution_task WHERE id=?",id));}
 @PostMapping("/api/processing/tasks/{id}/cancel") public Object cancel(@PathVariable String id){own(id);executor.cancel(id);return own(id);}
 @PostMapping("/api/processing/tasks/{id}/retry") public Object retry(@PathVariable String id){var task=own(id);if((!task.pool().equals("CPU")&&!quick.canReconcileResult(task))||!Set.of("FAILED","UNKNOWN").contains(task.status()))throw ProcessingException.invalid("仅支持安全的本地阶段恢复；云端请从衣物详情明确发起新任务。");executor.retry(id);return own(id);}
 @PostMapping("/api/processing/tasks/{id}/resume") public Object resume(@PathVariable String id){var task=own(id);if(!task.status().equals("WAITING_QUOTA"))throw ProcessingException.invalid("仅等待额度的任务可以立即重试。");var image=quotas.snapshot(task.owner()).image();if(image.used()>=image.limit())throw ProcessingException.invalid("今日额度仍不足（已用 "+image.used()+"/"+image.limit()+"），请先重置或调整额度。");store.resume(id);return own(id);}
 @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
 @GetMapping("/api/admin/processing") public Object admin(@RequestParam(defaultValue="1") int page){return Map.of("resources",executor.view(),"items",store.list(null,page,100));}
 public record ConfigEdit(ProcessingStore.Config limits,long revision){}
 @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
 @PutMapping("/api/admin/processing/config") public Object config(@RequestBody ConfigEdit request){return store.setConfig(request.limits(),request.revision(),ClosetIdentity.username());}
 @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
 @PostMapping("/api/admin/processing/tasks/{id}/cancel") public Object adminCancel(@PathVariable String id){executor.cancel(id);return store.get(id);}
}
