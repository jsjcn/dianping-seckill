package com.hmdp.support.knowledge;

import com.hmdp.support.business.BusinessGateway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,properties={"support.index-path=./target/delivery-test-index","support.index-retry-ms=600000","spring.datasource.url=jdbc:h2:mem:delivery-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
class PolicyDeliveryTest {
    @Autowired PolicyDeliveryService delivery;
    @Autowired KnowledgeRepository repository;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean BusinessGateway business;
    @BeforeEach void clean() { for(String table:List.of("support_policy_delivery","knowledge_index_event","knowledge_chunk","knowledge_document","knowledge_policy_lock")) jdbc.update("DELETE FROM "+table); }
    private KnowledgeDocument insert(int version,Instant from) {
        String key="1|100|COUPON_POLICY"; repository.ensurePolicyLock(key);
        var doc=new KnowledgeDocument(UUID.randomUUID().toString(),key,version,"1","100","COUPON_POLICY","测试政策","完整原文","{}",from,null,KnowledgeDocument.Status.PUBLISHED,
            KnowledgeDocument.SourceKind.SYNTHETIC_DEMO,"demo:policy-sync","editor","reviewer","a".repeat(64),2,Instant.now()); repository.insert(doc); return doc;
    }
    @Test void publicationIsDeliveredOnceAndWithdrawalAppendsTombstone() {
        var doc=insert(1,Instant.now().minusSeconds(60)); delivery.synchronize(); delivery.synchronize();
        verify(business,times(1)).bindPolicy("1","100",1L,doc.id(),1,doc.checksum()); assertThat(delivery.status("100").get("state")).isEqualTo("READY");
        jdbc.update("UPDATE knowledge_document SET status='WITHDRAWN' WHERE id=?",doc.id()); delivery.synchronize();
        verify(business).bindPolicy("1","100",2L,null,null,null); assertThat(delivery.status("100").get("state")).isEqualTo("READY");
    }
    @Test void uncertainDeliveryRetriesSameSequenceAndPayload() {
        var doc=insert(1,Instant.now().minusSeconds(60));
        doThrow(new IllegalStateException("response lost")).doNothing().when(business).bindPolicy(anyString(),anyString(),anyLong(),anyString(),anyInt(),anyString());
        delivery.synchronize(); assertThat(delivery.status("100").get("state")).isEqualTo("FAILED");
        jdbc.update("UPDATE support_policy_delivery SET lease_until=?",Timestamp.from(Instant.EPOCH)); delivery.synchronize();
        verify(business,times(2)).bindPolicy("1","100",1L,doc.id(),1,doc.checksum()); assertThat(delivery.status("100").get("state")).isEqualTo("READY");
    }
    @Test void lateAckCannotMarkNewDesiredPolicyReady() {
        var old=insert(1,Instant.now().minusSeconds(60));
        doAnswer(call->{ jdbc.update("UPDATE knowledge_document SET status='WITHDRAWN' WHERE id=?",old.id()); insert(2,Instant.now().minusSeconds(1)); delivery.reconcile("100"); return null; })
            .when(business).bindPolicy(eq("1"),eq("100"),eq(1L),eq(old.id()),eq(1),anyString());
        delivery.synchronize(); assertThat(delivery.status("100").get("state")).isEqualTo("PENDING"); assertThat(((Number)delivery.status("100").get("sequence_no")).longValue()).isEqualTo(2);
    }
    @Test void futurePolicyIsNotBoundBeforeItsEffectiveTime() {
        insert(1,Instant.now().plusSeconds(3600)); delivery.synchronize(); verifyNoInteractions(business);
        jdbc.update("UPDATE knowledge_document SET valid_from=?",Timestamp.from(Instant.now().minusSeconds(1))); delivery.synchronize(); assertThat(delivery.status("100").get("state")).isEqualTo("READY");
    }
    @Test void policyConflictStopsBindingAndCanRecoverAfterCorrection() {
        var one=insert(1,Instant.now().minusSeconds(60)); delivery.synchronize(); var two=insert(2,Instant.now().minusSeconds(30));
        delivery.synchronize(); assertThat(delivery.status("100").get("state")).isEqualTo("CONFLICT"); verify(business,times(1)).bindPolicy(anyString(),anyString(),anyLong(),anyString(),anyInt(),anyString());
        jdbc.update("UPDATE knowledge_document SET status='WITHDRAWN' WHERE id=?",two.id()); delivery.synchronize();
        assertThat(delivery.status("100").get("state")).isEqualTo("READY"); verify(business,times(2)).bindPolicy("1","100",1L,one.id(),1,one.checksum());
    }
}
