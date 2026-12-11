package com.example.inframanager.pullrequest;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.example.inframanager.TestcontainersConfiguration;
import com.example.inframanager.event.InboundEventRepository;
import com.example.inframanager.event.InboundEventWorker;
import com.example.inframanager.jira.JiraClient;
import com.example.inframanager.outbound.OutboundTaskRepository;
import com.example.inframanager.outbound.OutboundTaskWorker;
import com.example.inframanager.trello.TrelloClient;
import com.example.inframanager.work.ProcessingStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Приёмочный путь фазы 4 от начала до конца: Bitbucket постит событие пул-реквеста,
 * карточка Trello создаётся, затем перемещается, а связь между ними в промежутке
 * помнится.
 *
 * <p>Сам Trello подменяется на уровне интерфейса клиента, а не по HTTP: форма HTTP
 * покрыта контрактом самого клиента, а здесь важно, какие операции с карточкой выбирает
 * жизненный цикл.
 */
@SpringBootTest(properties = {
        "infra-manager.workers.scheduling-enabled=false",
        "infra-manager.bitbucket.enabled=true",
        "infra-manager.bitbucket.webhook-secret=hook-secret",
        "infra-manager.bitbucket.browse-url=https://bitbucket.local",
        "infra-manager.trello.enabled=true",
        "infra-manager.trello.key=test-key",
        "infra-manager.trello.token=test-token",
        "infra-manager.jira.enabled=true",
        "infra-manager.jira.base-url=https://jira.local",
        "infra-manager.jira.token=jira-token",
        "infra-manager.lifecycle.repos[0].project-key=INFRA",
        "infra-manager.lifecycle.repos[0].repo-slug=backend",
        "infra-manager.lifecycle.repos[0].trello-board-id=board-1",
        "infra-manager.lifecycle.repos[0].prefix=BACK",
        // Второй репозиторий на той же доске и с фоном — фон выборочен, и проверять
        // надо обе стороны выбора: и что он появляется, и что его отсутствие снимает.
        "infra-manager.lifecycle.repos[1].project-key=INFRA",
        "infra-manager.lifecycle.repos[1].repo-slug=frontend",
        "infra-manager.lifecycle.repos[1].trello-board-id=board-1",
        "infra-manager.lifecycle.repos[1].prefix=FRONT",
        "infra-manager.lifecycle.repos[1].cover=purple",
        // Объявлено здесь, а не унаследовано из application.yaml: имена колонок —
        // это то, что оказалось на конкретной доске, и переименование не должно ломать тесты.
        "infra-manager.lifecycle.event-to-list[0].event=pr:opened",
        "infra-manager.lifecycle.event-to-list[0].list=Review",
        "infra-manager.lifecycle.event-to-list[1].event=pr:reviewer:approved",
        "infra-manager.lifecycle.event-to-list[1].list=Approved",
        "infra-manager.lifecycle.event-to-list[2].event=pr:merged",
        "infra-manager.lifecycle.event-to-list[2].list=Merged",
        "infra-manager.lifecycle.event-to-list[3].event=pr:declined",
        "infra-manager.lifecycle.event-to-list[3].list=Declined",
        "infra-manager.lifecycle.branch-labels[0].branch=postgres",
        "infra-manager.lifecycle.branch-labels[0].label=test",
        "infra-manager.lifecycle.default-list=Review"
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class BitbucketPrFlowTest {

    private static final String URL = "/webhooks/bitbucket";
    private static final String SECRET = "hook-secret";
    /** Момент до секунды — в таком виде Trello принимает даты. */
    private static final String ISO_SECONDS = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private InboundEventWorker inboundWorker;
    @Autowired
    private OutboundTaskWorker outboundWorker;
    @Autowired
    private InboundEventRepository inboundEvents;
    @Autowired
    private OutboundTaskRepository outboundTasks;
    @Autowired
    private PrCardLinkRepository links;
    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private TrelloClient trelloClient;

    @MockitoBean
    private JiraClient jiraClient;

    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE inbound_event, outbound_task, pr_card_link RESTART IDENTITY");
        when(trelloClient.boardLists(eq("board-1"), anyString(), anyString(), anyString()))
                .thenReturn(List.of(
                        new TrelloClient.TrelloList("list-review", "Review", false),
                        new TrelloClient.TrelloList("list-approved", "Approved", false),
                        new TrelloClient.TrelloList("list-merged", "Merged", false)));
        when(trelloClient.boardLabels(eq("board-1"), anyString(), anyString(), anyInt()))
                .thenReturn(List.of());
        // Метки заводятся по мере надобности; id повторяет имя, чтобы в проверках было
        // видно, что именно повесили на карточку.
        when(trelloClient.createLabel(anyString(), anyString(), eq("board-1"), anyString(), anyString()))
                .thenAnswer(invocation -> new TrelloClient.TrelloLabel(
                        "label-" + invocation.getArgument(3), invocation.getArgument(3),
                        invocation.getArgument(4)));
        when(trelloClient.createCard(anyString(), anyString(), any()))
                .thenReturn(new TrelloClient.TrelloCard("card-1", "PR", "list-review", false));
        when(trelloClient.updateCard(anyString(), anyString(), anyString(), any()))
                .thenReturn(new TrelloClient.TrelloCard("card-1", "PR", "list-merged", false));
    }

    @Test
    void openingAPullRequestCreatesACardInTheReviewList() throws Exception {
        deliver("pr:opened", payload(42, "Fix the thing"));

        drain();

        ArgumentCaptor<TrelloClient.CreateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.CreateCardRequest.class);
        verify(trelloClient).createCard(eq("test-key"), eq("test-token"), request.capture());
        assertThat(request.getValue().idList()).isEqualTo("list-review");
        assertThat(request.getValue().name()).isEqualTo("BACK · Fix the thing");
        assertThat(request.getValue().desc())
                .contains("https://bitbucket.local/projects/INFRA/repos/backend/pull-requests/42")
                .contains("INFRA/backend")
                .contains("feature/thing → main");
        // Проект — чтобы на общей доске можно было отобрать карточки одного репозитория
        // фильтром; ветка — чтобы было видно, куда поедет изменение.
        // Claude: Ревьюер — чтобы фильтром найти всё, что ждёт его ревью.
        assertThat(request.getValue().idLabels()).isEqualTo("label-BACK,label-main,label-Ревьюер Reviewer One");
        // Дата начала — момент, когда карточка попала в свою первую колонку.
        assertThat(request.getValue().start()).matches(ISO_SECONDS);

        assertThat(links.findByProjectKeyAndRepoSlugAndPrId("INFRA", "backend", 42))
                .hasValueSatisfying(link -> {
                    assertThat(link.getTrelloCardId()).isEqualTo("card-1");
                    assertThat(link.getCurrentListId()).isEqualTo("list-review");
                    assertThat(link.isArchived()).isFalse();
                    // Дата начала помнится у себя, а не только на карточке: иначе
                    // перерисовывать доску было бы нечем.
                    assertThat(link.getListEnteredAt()).isNotNull();
                });
    }

    @Test
    void mergingMovesTheExistingCardInsteadOfCreatingASecondOne() throws Exception {
        deliver("pr:opened", payload(43, "Fix the thing"));
        drain();

        deliver("pr:merged", payload(43, "Fix the thing"));
        drain();

        verify(trelloClient).createCard(anyString(), anyString(), any());

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient).updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        assertThat(request.getValue().idList()).isEqualTo("list-merged");
        // Про архив не сказано ничего. Сказать «не в архиве» — это приказ достать
        // карточку оттуда, и обычное событие вернуло бы на доску всё, что с неё
        // убрали руками.
        assertThat(request.getValue().closed()).isNull();
        // Переезд переставляет дату начала: по ней на доске видно, когда PR влили.
        assertThat(request.getValue().start()).matches(ISO_SECONDS);
        // Срок при этом снимается, а не ставится: срок в прошлом Trello красит красным,
        // и доска, где каждая карточка просрочена, не сообщает ничего.
        assertThat(request.getValue().due()).isEqualTo("");
    }

    @Test
    void anEventIntoTheListTheCardAlreadySitsInDoesNotRestartItsClock() throws Exception {
        deliver("pr:opened", payload(73, "Fix"));
        drain();
        // Новые коммиты возвращают карточку туда же, где она и лежит: обесценивать
        // апрува нечего. Дата обязана устоять, иначе «в ревью с понедельника»
        // превратилось бы в «в ревью с последнего пуша».
        deliver("pr:from_ref_updated", payload(73, "Fix"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient).updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        assertThat(request.getValue().idList()).isEqualTo("list-review");
        assertThat(request.getValue().start()).isEqualTo(createdCardStart());
        assertThat(request.getValue().due()).isEqualTo("");
    }

    @Test
    void aReopenedPullRequestSendsTheCardBackAndRestartsItsClock() throws Exception {
        deliver("pr:opened", payload(74, "Fix"));
        drain();
        deliver("pr:merged", payload(74, "Fix"));
        drain();
        Instant whenMerged = links.findByProjectKeyAndRepoSlugAndPrId("INFRA", "backend", 74)
                .orElseThrow().getListEnteredAt();

        // Пул-реквест переоткрыли — карточка едет из «влито» обратно в ревью.
        deliver("pr:opened", payload(74, "Fix again"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient, org.mockito.Mockito.times(2))
                .updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        TrelloClient.UpdateCardRequest back = request.getAllValues().get(1);
        assertThat(back.idList()).isEqualTo("list-review");
        // С доски карточка при этом не уезжает: про архив здесь не сказано ничего.
        assertThat(back.closed()).isNull();

        // Колонка сменилась по-настоящему, значит и дата начала новая: карточка лежит
        // в ревью с этой минуты, а не с того дня, когда её влили. Сверяется по записи,
        // а не по запросу: в запрос момент уходит округлённым до секунды, и в тесте оба
        // события попадают в одну и ту же.
        assertThat(links.findByProjectKeyAndRepoSlugAndPrId("INFRA", "backend", 74))
                .hasValueSatisfying(link -> assertThat(link.getListEnteredAt()).isAfter(whenMerged));
    }

    @Test
    void anEventWithNoListMappingRefreshesContentWithoutMovingTheCard() throws Exception {
        deliver("pr:opened", payload(44, "Old title"));
        drain();

        deliver("pr:modified", payload(44, "New title"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient).updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        assertThat(request.getValue().idList()).isNull();
        assertThat(request.getValue().name()).isEqualTo("BACK · New title");
        // Дата начала уходит и здесь — она часть состояния карточки, а не разницы, —
        // но та же самая: колонку это событие не меняет. Именно это и делает
        // перерисовку доски возможной: обычное обновление проставляет дату заново.
        assertThat(request.getValue().start()).isEqualTo(createdCardStart());
        // А срок снимается: он выводится из отметки о выполнении, которой у этой
        // карточки нет. Потому перерисовка доски и убирает красноту, оставшуюся от
        // чьей-нибудь прошлой попытки датировать карточку сроком.
        assertThat(request.getValue().due()).isEqualTo("");
    }

    @Test
    void newCommitsSendAnApprovedCardBackForReview() throws Exception {
        deliver("pr:opened", payload(45, "Fix"));
        drain();
        deliver("pr:reviewer:approved", payload(45, "Fix"));
        drain();
        deliver("pr:from_ref_updated", payload(45, "Fix"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient, org.mockito.Mockito.times(2))
                .updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        assertThat(request.getAllValues()).extracting(TrelloClient.UpdateCardRequest::idList)
                .containsExactly("list-approved", "list-review");
    }

    @Test
    void deletingAPullRequestArchivesItsCard() throws Exception {
        deliver("pr:opened", payload(46, "Fix"));
        drain();

        deliver("pr:deleted", payload(46, "Fix"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient).updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        assertThat(request.getValue().closed()).isTrue();
        // И ничего кроме архивации: у удалённого пул-реквеста содержимого больше нет, и
        // переписать карточку тем, что осталось в payload'е, значило бы стереть с неё всё
        // полезное ровно перед тем, как убрать её с доски. Тем более что на пути с опросом
        // в payload'е только репозиторий и номер — больше взять неоткуда.
        assertThat(request.getValue().idList()).isNull();
        assertThat(request.getValue().name()).isNull();
        assertThat(request.getValue().desc()).isNull();
        assertThat(links.findByProjectKeyAndRepoSlugAndPrId("INFRA", "backend", 46))
                .hasValueSatisfying(link -> assertThat(link.isArchived()).isTrue());
    }

    @Test
    void deletingAPullRequestWeNeverMirroredDoesNothing() throws Exception {
        deliver("pr:deleted", payload(47, "Never seen"));

        drain();

        verify(trelloClient, never()).createCard(anyString(), anyString(), any());
        verify(trelloClient, never()).updateCard(anyString(), anyString(), anyString(), any());
    }

    @Test
    void redeliveryOfTheSameEventDoesNotTouchTrelloTwice() throws Exception {
        String body = payload(48, "Fix");
        deliver("pr:opened", body);
        deliver("pr:opened", body);

        drain();

        assertThat(inboundEvents.count()).isEqualTo(1);
        assertThat(outboundTasks.count()).isEqualTo(1);
        verify(trelloClient).createCard(anyString(), anyString(), any());
    }

    @Test
    void eventsForRepositoriesWeDoNotMirrorAreIgnored() throws Exception {
        deliver("pr:opened", payload(49, "Fix", "OTHER", "frontend"));

        drain();

        assertThat(outboundTasks.count()).isZero();
        assertThat(inboundEvents.findAll())
                .allSatisfy(e -> assertThat(e.getStatus()).isEqualTo(ProcessingStatus.DONE));
    }

    @Test
    void aForgedSignatureIsRejectedAndRecordsNothing() throws Exception {
        mockMvc.perform(post(URL)
                        .header("X-Event-Key", "pr:opened")
                        .header("X-Hub-Signature", "sha256=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(50, "Fix")))
                .andExpect(status().isUnauthorized());

        assertThat(inboundEvents.count()).isZero();
    }

    @Test
    void aMissingEventKeyHeaderIsRejected() throws Exception {
        String body = payload(51, "Fix");
        mockMvc.perform(post(URL)
                        .header("X-Hub-Signature", sign(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());

        assertThat(inboundEvents.count()).isZero();
    }

    @Test
    void aBranchWithAnIssueKeyGetsTheJiraSummaryInTheCardTitle() throws Exception {
        when(jiraClient.issue(eq("PROJ-100"), anyString()))
                .thenReturn(new JiraClient.Issue("PROJ-100",
                        new JiraClient.Issue.Fields("Починить деплой на STAGE")));

        deliver("pr:opened", payloadOnBranch(60, "fix stuff", "feature/PROJ-100-fix"));
        drain();

        ArgumentCaptor<TrelloClient.CreateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.CreateCardRequest.class);
        verify(trelloClient).createCard(anyString(), anyString(), request.capture());
        assertThat(request.getValue().name()).isEqualTo("BACK · [PROJ-100] Починить деплой на STAGE");

        assertThat(links.findByProjectKeyAndRepoSlugAndPrId("INFRA", "backend", 60))
                .hasValueSatisfying(link -> assertThat(link.getIssueKey()).isEqualTo("PROJ-100"));
    }

    @Test
    void aBrokenJiraStillProducesACardWithThePullRequestTitle() throws Exception {
        when(jiraClient.issue(eq("PROJ-101"), anyString()))
                .thenThrow(new IllegalStateException("jira is down"));

        deliver("pr:opened", payloadOnBranch(61, "fix stuff", "feature/PROJ-101-fix"));
        drain();

        ArgumentCaptor<TrelloClient.CreateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.CreateCardRequest.class);
        verify(trelloClient).createCard(anyString(), anyString(), request.capture());
        // Ключ по-прежнему известен из ветки, не хватает только summary.
        assertThat(request.getValue().name()).isEqualTo("BACK · [PROJ-101] fix stuff");
        assertThat(inboundEvents.findAll())
                .allSatisfy(e -> assertThat(e.getStatus()).isEqualTo(ProcessingStatus.DONE));
    }

    @Test
    void aPullRequestThatCannotBeMergedIsMarkedInTheCardTitle() throws Exception {
        deliver("pr:opened", conflictedPayload(63, "Fix", "CONFLICTED"));
        drain();

        ArgumentCaptor<TrelloClient.CreateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.CreateCardRequest.class);
        verify(trelloClient).createCard(anyString(), anyString(), request.capture());
        assertThat(request.getValue().name()).isEqualTo("⚠️ BACK · Fix");
    }

    @Test
    void theMarkGoesAwayWithTheConflict() throws Exception {
        deliver("pr:opened", conflictedPayload(64, "Fix", "CONFLICTED"));
        drain();

        deliver("pr:modified", conflictedPayload(64, "Fix", "CLEAN"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient).updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        assertThat(request.getValue().name()).isEqualTo("BACK · Fix");
    }

    @Test
    void aPullRequestNobodyAskedAboutMergingCarriesNoMark() throws Exception {
        // Так выглядит путь с вебхуками: результата пробного мержа в теле нет вовсе.
        // «Не знаем» — не повод пугать: значок ставится только по выясненному.
        deliver("pr:opened", payload(65, "Fix"));
        drain();

        ArgumentCaptor<TrelloClient.CreateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.CreateCardRequest.class);
        verify(trelloClient).createCard(anyString(), anyString(), request.capture());
        assertThat(request.getValue().name()).isEqualTo("BACK · Fix");
    }

    @Test
    void aBranchThatStandsForTestCarriesTheTestLabel() throws Exception {
        deliver("pr:opened", payloadIntoBranch(62, "Fix", "postgres"));
        drain();

        ArgumentCaptor<TrelloClient.CreateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.CreateCardRequest.class);
        verify(trelloClient).createCard(anyString(), anyString(), request.capture());
        assertThat(request.getValue().idLabels()).isEqualTo("label-BACK,label-test,label-Ревьюер Reviewer One");
        // Метка — для фильтра, а не подмена факта: куда именно поедет изменение,
        // в описании написано честно.
        assertThat(request.getValue().desc()).contains("feature/thing → postgres");
    }

    @Test
    void anApprovingReviewerKeepsTheSameLabel() throws Exception {
        // Claude: «✔» — вердикт, а не человек: попади он в метку, после апрува на доске
        // завелась бы вторая метка того же ревьюера, без его цвета.
        deliver("pr:opened", payload(66, "Fix").replace("\"approved\":false", "\"approved\":true"));
        drain();

        ArgumentCaptor<TrelloClient.CreateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.CreateCardRequest.class);
        verify(trelloClient).createCard(anyString(), anyString(), request.capture());
        assertThat(request.getValue().idLabels()).isEqualTo("label-BACK,label-main,label-Ревьюер Reviewer One");
        assertThat(request.getValue().desc()).contains("Reviewer One ✔");
    }

    @Test
    void aCardFromARepositoryWithAColourGetsItsCoverInASecondRequest() throws Exception {
        deliver("pr:opened", payload(70, "Fix", "INFRA", "frontend"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        // Второй запрос, а не поле в первом: обложку понимает только PUT.
        verify(trelloClient).updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        assertThat(request.getValue().cover()).isEqualTo(new TrelloClient.Cover("purple", "normal"));
        // И ничего кроме обложки: карточка только что создана ровно такой, какой нужно.
        assertThat(request.getValue().idList()).isNull();
        assertThat(request.getValue().name()).isNull();
    }

    @Test
    void movingACardRepeatsItsCoverInTheSameRequest() throws Exception {
        deliver("pr:opened", payload(71, "Fix", "INFRA", "frontend"));
        drain();
        deliver("pr:merged", payload(71, "Fix", "INFRA", "frontend"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient, org.mockito.Mockito.times(2))
                .updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        // Перемещение несёт фон с собой: команда описывает желаемое состояние карточки
        // целиком, а не разницу, — потому и повтор задачи ничего не портит.
        TrelloClient.UpdateCardRequest move = request.getAllValues().get(1);
        assertThat(move.idList()).isEqualTo("list-merged");
        assertThat(move.cover()).isEqualTo(new TrelloClient.Cover("purple", "normal"));
    }

    @Test
    void aRepositoryWithoutAColourLeavesItsCardsWithoutACover() throws Exception {
        deliver("pr:opened", payload(72, "Fix"));
        drain();

        // Снимать у новой карточки нечего, так что и лишнего запроса нет.
        verify(trelloClient, never()).updateCard(anyString(), anyString(), anyString(), any());

        deliver("pr:merged", payload(72, "Fix"));
        drain();

        ArgumentCaptor<TrelloClient.UpdateCardRequest> request =
                ArgumentCaptor.forClass(TrelloClient.UpdateCardRequest.class);
        verify(trelloClient).updateCard(eq("card-1"), anyString(), anyString(), request.capture());
        // Пустое значение — это «снять»: цвет, убранный из конфигурации или повешенный
        // руками, должен уйти и с доски.
        assertThat(request.getValue().cover()).isEqualTo("");
    }

    private void drain() {
        inboundWorker.runOnce();
        outboundWorker.runOnce();
    }

    /** @return дата начала, с которой карточку завели, — чтобы сверять, что она устояла */
    private String createdCardStart() {
        ArgumentCaptor<TrelloClient.CreateCardRequest> created =
                ArgumentCaptor.forClass(TrelloClient.CreateCardRequest.class);
        verify(trelloClient).createCard(anyString(), anyString(), created.capture());
        return created.getValue().start();
    }

    private void deliver(String eventKey, String body) throws Exception {
        mockMvc.perform(post(URL)
                        .header("X-Event-Key", eventKey)
                        .header("X-Hub-Signature", sign(body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    private String payload(long prId, String title) {
        return payload(prId, title, "INFRA", "backend", "feature/thing");
    }

    private String payloadOnBranch(long prId, String title, String branch) {
        return payload(prId, title, "INFRA", "backend", branch);
    }

    private String payload(long prId, String title, String projectKey, String repoSlug) {
        return payload(prId, title, projectKey, repoSlug, "feature/thing");
    }

    private String payload(long prId, String title, String projectKey, String repoSlug, String branch) {
        return payload(prId, title, projectKey, repoSlug, branch, "main");
    }

    private String payloadIntoBranch(long prId, String title, String targetBranch) {
        return payload(prId, title, "INFRA", "backend", "feature/thing", targetBranch);
    }

    /**
     * Тело с результатом пробного мержа — ровно в том виде, в каком его кладёт в журнал
     * путь с опросом. Доставляется здесь вебхуком, потому что проверяется, что с этим
     * делает обработчик, а не откуда оно взялось.
     */
    private String conflictedPayload(long prId, String title, String outcome) {
        return """
                {"eventKey":"pr:event","actor":{"name":"kras","displayName":"Grigory"},
                 "pullRequest":{"id":%d,"title":"%s","state":"OPEN",
                  "properties":{"mergeResult":{"outcome":"%s","current":true}},
                  "fromRef":{"displayId":"feature/thing",
                             "repository":{"slug":"backend","project":{"key":"INFRA"}}},
                  "toRef":{"displayId":"main",
                           "repository":{"slug":"backend","project":{"key":"INFRA"}}},
                  "author":{"user":{"name":"kras","displayName":"Grigory"}},
                  "reviewers":[{"user":{"displayName":"Reviewer One"},"approved":false}]}}
                """.formatted(prId, title, outcome);
    }

    private String payload(long prId, String title, String projectKey, String repoSlug,
                           String branch, String targetBranch) {
        return """
                {"eventKey":"pr:event","actor":{"name":"kras","displayName":"Grigory"},
                 "pullRequest":{"id":%d,"title":"%s","state":"OPEN",
                  "fromRef":{"displayId":"%s",
                             "repository":{"slug":"%s","project":{"key":"%s"}}},
                  "toRef":{"displayId":"%s",
                           "repository":{"slug":"%s","project":{"key":"%s"}}},
                  "author":{"user":{"name":"kras","displayName":"Grigory"}},
                  "reviewers":[{"user":{"displayName":"Reviewer One"},"approved":false}]}}
                """.formatted(prId, title, branch, repoSlug, projectKey, targetBranch, repoSlug, projectKey);
    }

    private static String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
