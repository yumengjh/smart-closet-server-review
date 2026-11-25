package com.smartcloset.agent;

import com.smartcloset.persistence.SqlDialect;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.*;

/** Evidence captured at execution time. Never part of model history. */
@Service
public class AgentTraceService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final AgentRepository repo;
    private final TransactionTemplate tx;
    private final Map<String,List<String>> redactions=new ConcurrentHashMap<>();
    private static final Set<String> PRIVATE_KEYS=Set.of("apikey","callbacktoken","authorization","secret","baseurl","callbackurl","image","image_url","password","heightcm","weightkg","bust","waist","hips");
    public AgentTraceService(JdbcTemplate db,ObjectMapper json,AgentRepository repo,PlatformTransactionManager manager) {
        this.db=db;this.json=json;this.repo=repo;this.tx=new TransactionTemplate(manager);
    }
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AgentTraceService.class);
    /** Issue #126: traces are debugging evidence, not an archive. Runs older than this many days are deleted (0 or less keeps them forever). */
    @org.springframework.beans.factory.annotation.Value("${closet.agent.trace-retention-days:30}") private int retentionDays=30;
    private java.util.concurrent.ScheduledExecutorService janitor;
    @jakarta.annotation.PostConstruct
    void startJanitor() {
        janitor=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"agent-trace-janitor");t.setDaemon(true);return t;});
        janitor.scheduleWithFixedDelay(()->{try{purgeExpired();}catch(RuntimeException e){log.warn("agent trace purge failed: {}",e.getClass().getSimpleName());}},1,6*60,java.util.concurrent.TimeUnit.MINUTES);
    }
    @jakarta.annotation.PreDestroy void stopJanitor() { if(janitor!=null)janitor.shutdownNow(); }
    /** Deletes finished trace runs (and, by cascade, their events and board links) older than the retention period. */
    public int purgeExpired() {
        if(retentionDays<=0)return 0;
        int removed=db.update("DELETE FROM agent_trace_run WHERE created_at<? AND status<>'RUNNING'",System.currentTimeMillis()-retentionDays*86_400_000L);
        if(removed>0)log.info("agent trace purge removed={} retentionDays={}",removed,retentionDays);
        return removed;
    }
    @jakarta.annotation.PostConstruct
    public void recoverInterruptedRuns() {
        for(String request:db.query("SELECT request_id FROM agent_trace_run WHERE status='RUNNING'",(r,n)->r.getString(1))) {
            append(request,"end","INTERRUPTED","服务重启，运行中断",Map.of("message","服务重启，旧运行已中断。此前记录仍可查看，未自动重试。"));
            finish(request,"INTERRUPTED");
        }
        db.update("UPDATE agent_session SET active_run=NULL,active_at=NULL WHERE active_run IN (SELECT request_id FROM agent_message WHERE status='RUNNING' AND role='assistant')");
        db.update("UPDATE agent_message SET status='FAILED',content='服务重启，回复中断。可查看已保存的决策与执行记录。' WHERE status='RUNNING' AND role='assistant'");
    }
    public void start(String session,String request,List<String> hidden) {
        redactions.put(request,hidden.stream().filter(s->s!=null&&!s.isBlank()).distinct().toList());
        db.update("INSERT INTO agent_trace_run(request_id,session_id,status,created_at) VALUES(?,?,'RUNNING',?)",request,session,System.currentTimeMillis());
    }
    public void finish(String request,String status) {
        db.update("UPDATE agent_trace_run SET status=? WHERE request_id=?",status,request);redactions.remove(request);
    }
    public Map<String,Object> append(String request,String phase,String status,String label,Object detail) {
        JsonNode safe=capSize(sanitize(request,json.valueToTree(detail)));
        return tx.execute(t->{
            Long seq=db.queryForObject("SELECT next_seq FROM agent_trace_run WHERE request_id=? FOR UPDATE",Long.class,request)+1;
            db.update("UPDATE agent_trace_run SET next_seq=? WHERE request_id=?",seq,request);
            long now=System.currentTimeMillis();
            db.update("INSERT INTO agent_trace_event VALUES(?,?,?,?,?,?,?)",request,seq,phase,status,label,json.writeValueAsString(safe),now);
            return Map.of("requestId",request,"seq",seq,"phase",phase,"status",status,"label",label,"createdAt",now);
        });
    }
    /** Personal details that can sit in free text (chat, memories, tool results): contact, identity, age, sex, birthday, address. */
    private static final java.util.List<java.util.regex.Pattern> PERSONAL_TEXT=java.util.List.of(
        java.util.regex.Pattern.compile("(?<![0-9])1[3-9][0-9]{9}(?![0-9])"),
        java.util.regex.Pattern.compile("(?<![0-9])[0-9]{17}[0-9Xx](?![0-9])"),
        java.util.regex.Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
        java.util.regex.Pattern.compile("[0-9]{1,3}\\s*岁"),
        java.util.regex.Pattern.compile("(?:性别|生日|出生(?:日期)?|住址|地址|微信号?)\\s*[:：=是为]?\\s*[^\\s，。；;,\\n]{1,30}"),
        java.util.regex.Pattern.compile("(?:住在|家在)[^，。；;,\\n]{2,30}"),
        java.util.regex.Pattern.compile("(?:我是|是个?)(?:男生|女生|男性|女性|男孩|女孩)"));
    JsonNode sanitize(String request,JsonNode value) {
        if(value.isObject()) {
            var result=json.createObjectNode();boolean personal=value.path("category").isTextual()&&"PERSONAL".equals(value.path("category").asText());
            value.properties().forEach(e->result.set(e.getKey(),PRIVATE_KEYS.contains(e.getKey().toLowerCase(Locale.ROOT))||personal&&Set.of("content","evidence").contains(e.getKey())?json.valueToTree("[已隐藏]"):sanitize(request,e.getValue())));
            return result;
        }
        if(value.isArray()){var result=json.createArrayNode();value.forEach(v->result.add(sanitize(request,v)));return result;}
        if(value.isTextual()) {
            String text=value.asText();for(String hidden:redactions.getOrDefault(request,List.of()))text=text.replace(hidden,"[已隐藏]");
            text=text.replaceAll("data:image/[^\\s\"']+","[图片数据已隐藏]");
            text=text.replaceAll("(?i)(?:Bearer\\s+)[A-Za-z0-9._~+/=-]+","Bearer [已隐藏]");
            text=text.replaceAll("(?i)(身高|体重|胸围|腰围|臀围|三围|体脂|height|weight)\\s*[:：=]?\\s*\\d+(?:\\.\\d+)?\\s*(?:cm|kg|厘米|公斤|千克)?","$1[已隐藏]");
            for(var pattern:PERSONAL_TEXT)text=pattern.matcher(text).replaceAll("[个人信息已隐藏]");
            return json.valueToTree(text);
        }
        return value;
    }
    private static final int MAX_DETAIL_CHARACTERS=200_000;
    /** A single event never stores more than this; a longer one keeps its head and says how long it was. */
    private JsonNode capSize(JsonNode safe) {
        String text=json.writeValueAsString(safe);
        if(text.length()<=MAX_DETAIL_CHARACTERS)return safe;
        var out=json.createObjectNode();out.put("truncated",true);out.put("characters",text.length());out.put("head",text.substring(0,MAX_DETAIL_CHARACTERS/2));return out;
    }
    private void owned(String owner,String session,String request) {
        repo.session(owner,session);
        if(db.queryForObject("SELECT COUNT(*) FROM agent_trace_run WHERE request_id=? AND session_id=?",Integer.class,request,session)!=1)throw AgentRepository.notFound();
    }
    public Object list(String owner,String session,String request,long after,int limit) {
        repo.session(owner,session);
        if(db.queryForObject("SELECT COUNT(*) FROM agent_trace_run WHERE request_id=? AND session_id=?",Integer.class,request,session)==0)
            return Map.of("available",false,"items",List.of(),"hasMore",false,"message","当时未记录详细调试信息。");
        int size=Math.max(1,Math.min(100,limit));
        var items=db.query("SELECT seq,phase,status,label,created_at FROM agent_trace_event WHERE request_id=? AND seq>? ORDER BY seq LIMIT ?",
            (r,n)->Map.<String,Object>of("requestId",request,"seq",r.getLong("seq"),"phase",r.getString("phase"),"status",r.getString("status"),"label",r.getString("label"),"createdAt",r.getLong("created_at")),request,Math.max(0,after),size+1);
        boolean more=items.size()>size;if(more)items=items.subList(0,size);
        return Map.of("available",true,"status",db.queryForObject("SELECT status FROM agent_trace_run WHERE request_id=?",String.class,request),"items",items,"hasMore",more);
    }
    public Object detail(String owner,String session,String request,long seq) {
        owned(owner,session,request);
        return db.query("SELECT detail_json FROM agent_trace_event WHERE request_id=? AND seq=?",(r,n)->json.readTree(r.getString(1)),request,seq).stream().findFirst().orElseThrow(AgentRepository::notFound);
    }
    public void linkBoard(String session,String board,String request) {
        // Board traces are keyed by UUID (boardEvent rejects anything else); migrated drafts such as "legacy:<uuid>" are simply not traced.
        if(!isUuid(board))return;
        db.update(SqlDialect.of(db).upsert("agent_trace_board", "session_id,board_id,request_id", "session_id,board_id,request_id"),session,board,request);
    }
    private static boolean isUuid(String value){try{return value!=null&&UUID.fromString(value).toString().equalsIgnoreCase(value);}catch(IllegalArgumentException e){return false;}}
    public Object boardEvent(String owner,String session,JsonNode input) {
        repo.session(owner,session);
        if(input==null||!input.isObject()||json.writeValueAsBytes(input).length>200000)throw AgentRepository.invalid("画板追踪数据无效或过大。");
        String event=input.path("eventId").asText(),board=input.path("boardId").asText();
        try{UUID.fromString(event);UUID.fromString(board);}catch(Exception e){throw AgentRepository.invalid("追踪 ID 无效。");}
        var requests=db.query("SELECT request_id FROM agent_trace_board WHERE session_id=? AND board_id=? ORDER BY request_id",(r,n)->r.getString(1),session,board);
        if(requests.isEmpty())throw AgentRepository.notFound();
        if(!input.path("workspaceId").asText().equals("agent:"+session))throw AgentRepository.invalid("画板工作区不匹配。");
        String source=input.path("source").asText();
        if(!Set.of("agent","manual-drag","manual-transform","manual-role","manual-layer","manual-edit","default-layout","undo","redo","restore","proposal").contains(source))throw AgentRepository.invalid("追踪来源无效。");
        var detail=json.createObjectNode();
        for(String key:List.of("eventId","deviceId","clientSequence","occurredAt","workspaceId","boardId","source","operationId","runId","beforeVersion","afterVersion","ackStatus","message"))if(input.has(key))detail.set(key,input.get(key));
        detail.put("evidenceSource","CLIENT_REPORTED");
        for(String key:List.of("before","after"))if(input.has(key))detail.set(key,safeScene(input.path(key)));
        return tx.execute(t->{
            db.queryForObject("SELECT id FROM agent_session WHERE id=? FOR UPDATE",String.class,session);
            if(db.queryForObject("SELECT COUNT(*) FROM agent_trace_client_event WHERE session_id=? AND event_id=?",Integer.class,session,event)>0)return Map.of("duplicate",true);
            db.update("INSERT INTO agent_trace_client_event VALUES(?,?)",session,event);
            Object summary=Map.of();for(String request:requests)summary=append(request,"canvas",source.equals("restore")?"RESTORED":"REPORTED","客户端画布记录 · "+source,detail);return summary;
        });
    }
    public JsonNode safeScene(JsonNode scene) {
        var result=json.createObjectNode();if(scene.has("version"))result.set("version",scene.get("version"));var elements=result.putArray("elements");
        if(scene.path("elements").size()>100)throw AgentRepository.invalid("画布过大。");
        for(var item:scene.path("elements")) {
            var safe=json.createObjectNode();
            for(String key:List.of("elementId","kind","garmentId","role","assetId","assetKind","garmentRevision","revision","personPartId","x","y","width","height","rotation","zIndex","flipX","cropX","cropY","cropWidth","cropHeight"))if(item.has(key))safe.set(key,item.get(key));
            elements.add(safe);
        }
        return result;
    }
}
