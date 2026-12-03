package com.hmdp.support.conversation;

import com.hmdp.support.auth.Actor;
import com.hmdp.support.common.SupportException;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,properties={"support.index-path=./target/conversation-test-index","support.index-retry-ms=600000","spring.datasource.url=jdbc:h2:mem:conversation-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
class ConversationStoreTest {
    @Autowired ConversationStore store;
    @Autowired JdbcTemplate jdbc;
    private final Actor user=new Actor("101",Actor.Role.CUSTOMER,Set.of());
    @BeforeEach void clean() { for(String table:List.of("support_turn","support_message","support_task","support_conversation")) jdbc.update("DELETE FROM "+table); }
    @Test void duplicateMessageReturnsSameTurnWithoutDuplicatingHistory() {
        var conversation=store.create(user);
        var first=store.accept(user,conversation.id(),0,"client1","你好");
        var duplicate=store.accept(user,conversation.id(),0,"client1","你好");
        assertThat(duplicate).isEqualTo(first); assertThat(store.history(user,conversation.id())).hasSize(1);
        assertThatThrownBy(() -> store.accept(user,conversation.id(),1,"client1","修改内容"))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("MESSAGE_ID_REUSED");
    }
    @Test void conversationOwnershipCannotBeOverriddenByRoleOrId() {
        var conversation=store.create(user); var other=new Actor("102",Actor.Role.ADMIN,Set.of());
        assertThatThrownBy(() -> store.get(other,conversation.id())).isInstanceOf(SupportException.class);
        assertThatThrownBy(() -> store.accept(other,conversation.id(),0,"m","hello")).isInstanceOf(SupportException.class);
    }
    @Test void newMessageInvalidatesLateModelResult() {
        var conversation=store.create(user); var first=store.accept(user,conversation.id(),0,"a","订单100");
        var lease=store.claim(first.messageId()).orElseThrow();
        var next=store.accept(user,conversation.id(),1,"b","换成订单200");
        assertThat(store.isCurrent(lease)).isFalse();
        assertThat(store.finish(lease,conversation.task(),Map.of("text","旧结果"),"旧结果","BOT")).isFalse();
        assertThat(store.turn(user,conversation.id(),first.messageId()).state()).isEqualTo("STALE");
        assertThat(store.claim(next.messageId())).isPresent();
        assertThat(store.history(user,conversation.id())).extracting(ContextBuilder.Message::content).containsExactly("订单100","换成订单200");
    }
    @Test void onlyOneWorkerCanClaimSameTurn() throws Exception {
        var conversation=store.create(user); var turn=store.accept(user,conversation.id(),0,"a","问题");
        try(var executor=Executors.newFixedThreadPool(2)) {
            var one=executor.submit(() -> store.claim(turn.messageId())); var two=executor.submit(() -> store.claim(turn.messageId()));
            assertThat((one.get(5,TimeUnit.SECONDS).isPresent()?1:0)+(two.get(5,TimeUnit.SECONDS).isPresent()?1:0)).isEqualTo(1);
        }
    }
    @Test void expiredLeaseCanBeRecoveredAndOldWorkerCannotCommit() {
        var conversation=store.create(user); var turn=store.accept(user,conversation.id(),0,"a","问题");
        var old=store.claim(turn.messageId()).orElseThrow();
        jdbc.update("UPDATE support_turn SET lease_until=? WHERE message_id=?",Timestamp.from(Instant.EPOCH),turn.messageId());
        var replacement=store.claim(turn.messageId()).orElseThrow();
        assertThat(replacement.token()).isNotEqualTo(old.token());
        assertThat(store.checkpoint(old,conversation.task())).isFalse();
        assertThat(store.finish(replacement,conversation.task(),Map.of("text","新结果"),"新结果","BOT")).isTrue();
    }
    @Test void finishIsIdempotentAndHumanModeStopsBotClaims() {
        var conversation=store.create(user); var turn=store.accept(user,conversation.id(),0,"a","转人工"); var lease=store.claim(turn.messageId()).orElseThrow();
        assertThat(store.finish(lease,conversation.task(),Map.of("text","转人工"),"转人工","WAITING_HUMAN")).isTrue();
        assertThat(store.finish(lease,conversation.task(),Map.of("text","重复"),"重复","BOT")).isFalse();
        var humanMessage=store.accept(user,conversation.id(),1,"b","补充说明");
        assertThat(humanMessage.state()).isEqualTo("HUMAN_QUEUED"); assertThat(store.claim(humanMessage.messageId())).isEmpty();
    }
    @Test void historyOrdersBySequenceEvenWhenWallClockTimestampsMatch() {
        var conversation=store.create(user); var turn=store.accept(user,conversation.id(),0,"a","第一句"); var lease=store.claim(turn.messageId()).orElseThrow();
        store.finish(lease,conversation.task(),Map.of(),"回复","BOT"); store.accept(user,conversation.id(),1,"b","第二句");
        jdbc.update("UPDATE support_message SET created_at=? WHERE conversation_id=?",Timestamp.from(Instant.EPOCH),conversation.id());
        assertThat(store.history(user,conversation.id())).extracting(ContextBuilder.Message::content).containsExactly("第一句","回复","第二句");
    }
    @Test void staleClientVersionCannotOverwriteNewMessage() {
        var conversation=store.create(user); store.accept(user,conversation.id(),0,"a","第一句");
        assertThatThrownBy(() -> store.accept(user,conversation.id(),0,"b","第二句"))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("CONVERSATION_CHANGED");
    }
    @Test void taskResumeIsScopedToConversationEvenForTheSameCustomer() {
        var first=store.create(user);var second=store.create(user);
        var accepted=store.accept(user,first.id(),0,"resume","继续旧任务");var lease=store.claim(accepted.messageId()).orElseThrow();
        assertThatThrownBy(()->store.resumable(lease,second.task().taskId())).isInstanceOf(SupportException.class)
            .extracting("code").isEqualTo("FORBIDDEN");
        assertThat(store.resumable(lease,first.task().taskId()).taskId()).isEqualTo(first.task().taskId());
    }
}
