package com.pil97.ticketing.reservation.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pil97.ticketing.common.jwt.JwtProvider;
import com.pil97.ticketing.member.domain.Member;
import com.pil97.ticketing.member.domain.repository.MemberRepository;
import com.pil97.ticketing.queue.application.QueueService;
import com.pil97.ticketing.showtimeseat.domain.ShowtimeSeatStatus;
import com.pil97.ticketing.support.consistency.ConsistencyFixture;
import com.pil97.ticketing.support.consistency.ConsistencyFixture.SeatRef;
import com.pil97.ticketing.support.outbox.OutboxFixture;
import com.pil97.ticketing.support.scheduling.SchedulerExclusionConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * TASK-025-2 (#131) 예매 E2E 회귀 테스트: 로그인 → 대기열 → 선점 → 예약 → (A) 결제 전 취소 / (B) 결제 후 환불
 *
 * <p>실제 Security 필터·컨트롤러·서비스·MariaDB·Redis를 사용한다 (Mock 없음).
 * 로그인 응답의 accessToken을 Bearer 헤더로 보내고, 앞 단계 응답의 ID를 다음 요청에 넘긴다.
 * 입장 토큰·HOLD·예약·결제를 직접 만들지 않는다. 대기열 입장은 스케줄러가 위임하는 QueueService.admitTopMembers(eventId)로 처리한다.
 *
 * <p>Redis 격리: 이 클래스 전용 Redis 컨테이너를 spring.data.redis.host/port로 연결한다.
 * StringRedisTemplate(대기열·인증 토큰·멱등성·Rate Limit·캐시)과 RedissonClient(좌석 락)가 모두 이 속성을 읽는다.
 * 다른 테스트 context의 QueueScheduler는 공유 Redis(application-test.yml)에 연결되므로 이 클래스의 대기열을 볼 수 없고,
 * 이 클래스의 context는 SchedulerExclusionConfig로 QueueScheduler가 없다. 컨테이너는 클래스 종료 시 context와 함께 폐기한다.
 *
 * <p>테스트 트랜잭션을 두지 않는다: 각 요청은 서비스 트랜잭션에서 커밋되고, 최종 상태는 JDBC autocommit으로 새로 읽는다.
 * 정리는 이 테스트가 만든 회원·좌석 범위의 행과 이 테스트가 쓴 Redis key로 한정한다.
 *
 * <p>RED 정책: RED_NOT_APPLICABLE (TASK-025-2 MASTER 승인) - 기존 운영 동작을 연결하는 회귀 테스트
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ConsistencyFixture.class, OutboxFixture.class, SchedulerExclusionConfig.class})
@DirtiesContext
class ReservationFlowE2EIntegrationTest {

  private static final String RESERVATION_PREFIX = "idempotency:reservation";
  private static final String PAYMENT_PREFIX = "idempotency:payment";
  private static final List<String> RATE_LIMIT_APIS = List.of("HOLD", "RESERVATION", "PAYMENT");
  private static final int REDIS_PORT = 6379;

  // CI 서비스 컨테이너와 같은 이미지 (.github/workflows/ci.yml)
  @Container
  private static final GenericContainer<?> REDIS =
    new GenericContainer<>(DockerImageName.parse("redis:7.2")).withExposedPorts(REDIS_PORT);

  @DynamicPropertySource
  static void redisProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.data.redis.host", REDIS::getHost);
    registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(REDIS_PORT));
  }

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private ApplicationContext context;
  @Autowired private ConsistencyFixture fixture;
  @Autowired private OutboxFixture outbox;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private StringRedisTemplate stringRedisTemplate;
  @Autowired private RedissonClient redissonClient;
  @Autowired private MemberRepository memberRepository;
  @Autowired private PasswordEncoder passwordEncoder;
  @Autowired private JwtProvider jwtProvider;
  @Autowired private QueueService queueService;

  // 식별자를 얻는 즉시 기록해 중간 실패에도 이 테스트가 만든 데이터만 정리한다
  private Long memberId;
  private Long eventId;
  private Long showtimeSeatId;

  @BeforeEach
  void setUp() throws Exception {
    SchedulerExclusionConfig.assertNoScheduledTasks(context);
    assertRedisIsolated();
  }

  /**
   * 정리 순서: Outbox → 좌석 범위 DB 행·fixture Redis key → 대기열 → 회원 Redis key → 회원 행
   * - 앞 단계가 실패해도 다음 단계를 시도한다. 의존 행이 남아 있으면 FK가 삭제를 거부하므로 남의 행이나 참조 중인 행은 지워지지 않는다
   * - 최초 예외를 그대로 던지고 이후 예외는 suppressed로 붙인다 (정리 실패를 성공으로 처리하지 않는다)
   */
  @AfterEach
  void tearDown() {
    Throwable failure = null;
    try {
      if (showtimeSeatId != null && memberId != null) {
        // 응답 ID가 아니라 이 테스트의 회원·회차좌석으로 DB에서 찾은 예약만 Outbox 정리 대상으로 등록한다
        failure = attempt(failure, () -> ownReservationIds().forEach(outbox::trackReservation));
      }
      failure = attempt(failure, outbox::cleanup);
      failure = attempt(failure, fixture::cleanup);
      if (eventId != null) {
        Long id = eventId;
        failure = attempt(failure, () -> queueService.cleanUpEndedQueue(id));
      }
      if (memberId != null) {
        Long id = memberId;
        failure = attempt(failure, () -> stringRedisTemplate.delete("token:user:" + id));
        failure = attempt(failure, () -> stringRedisTemplate.delete("refresh:" + id));
        // API별 key를 각각 시도한다 (앞 key 삭제 실패가 뒤 key 삭제를 막지 않도록)
        for (String api : RATE_LIMIT_APIS) {
          failure = attempt(failure, () -> stringRedisTemplate.delete("rate:limit:" + id + ":" + api));
        }
        failure = attempt(failure, () -> jdbcTemplate.update("delete from members where id = ?", id));
      }
    } finally {
      memberId = null;
      eventId = null;
      showtimeSeatId = null;
    }
    if (failure instanceof RuntimeException e) {
      throw e;
    }
    if (failure instanceof Error e) {
      throw e;
    }
  }

  private static Throwable attempt(Throwable failure, Runnable step) {
    try {
      step.run();
    } catch (RuntimeException | Error e) {
      if (failure == null) {
        return e;
      }
      // 같은 인스턴스가 다시 오면 addSuppressed가 IllegalArgumentException(self-suppression)을 던져 후속 정리가 중단되므로 건너뛴다
      if (e != failure) {
        failure.addSuppressed(e);
      }
    }
    return failure;
  }

  // ===================== A. 결제 전 예약 취소 =====================

  @Test
  @DisplayName("A: 로그인 → 대기열 → 선점 → 예약(PENDING) → 결제 전 취소 204 → 예약 CANCELLED, HOLD CANCELLED, 같은 회차·좌석 AVAILABLE, 결제 0건")
  void e2e_loginQueueHoldReserve_thenCancelBeforePayment_releasesSeat() throws Exception {
    Reserved r = loginQueueHoldReserve();

    MvcResult cancel = mockMvc.perform(authorized(delete("/reservations/" + r.reservationId()), r.accessToken()))
      .andReturn();
    assertThat(cancel.getResponse().getStatus()).as("취소 HTTP 상태").isEqualTo(204);
    assertThat(cancel.getResponse().getContentAsByteArray()).as("취소 응답 본문").isEmpty();

    assertThat(fixture.reservationStatus(r.reservationId())).as("예약 상태").isEqualTo("CANCELLED");
    assertThat(holdIdOfReservation(r.reservationId())).as("예약에 연결된 HOLD").isEqualTo(r.holdId());
    assertThat(fixture.holdStatus(r.holdId())).as("HOLD 상태").isEqualTo("CANCELLED");
    assertThat(seatStatus(r.showtimeId(), r.seatId())).as("같은 회차·좌석 상태").isEqualTo("AVAILABLE");
    assertThat(fixture.payments(r.reservationId())).as("해당 예약의 결제").isEmpty();
  }

  // ===================== B. 결제 성공 후 환불 =====================

  @Test
  @DisplayName("B: 로그인 → 대기열 → 선점 → 예약 → 결제 201 SUCCESS → 환불 200 REFUNDED → 결제 REFUNDED, 예약 CANCELLED, HOLD REFUNDED, 같은 회차·좌석 AVAILABLE")
  void e2e_loginQueueHoldReserve_thenPayAndRefund_releasesSeat() throws Exception {
    Reserved r = loginQueueHoldReserve();

    // 결제
    MvcResult pay = mockMvc.perform(authorized(post("/payments"), r.accessToken())
        .header("Idempotency-Key", fixture.idempotencyKey(PAYMENT_PREFIX))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"reservationId\":" + r.reservationId() + ",\"amount\":150000,\"forceFailure\":false}"))
      .andReturn();
    JsonNode payData = successData(pay, 201, "결제");
    assertThat(payData.path("status").asText()).as("결제 응답 status").isEqualTo("SUCCESS");
    long paymentId = jsonLong(payData, "paymentId", "결제 응답 paymentId");
    assertThat(payData.has("paidAt")).as("결제 응답 paidAt 필드").isTrue();
    assertThat(payData.get("paidAt").isNull()).as("결제 응답 paidAt non-null").isFalse();
    assertThat(payData.has("refundedAt")).as("결제 응답 refundedAt 필드").isTrue();
    assertThat(payData.get("refundedAt").isNull()).as("결제 응답 refundedAt 명시적 null").isTrue();

    // 환불 전: 같은 예약의 결제가 응답 paymentId와 일치하고 결제 완료 상태
    List<Map<String, Object>> payments = fixture.payments(r.reservationId());
    assertThat(payments).as("해당 예약의 결제").hasSize(1);
    assertThat(((Number) payments.get(0).get("id")).longValue()).as("결제 행 ID = 응답 paymentId").isEqualTo(paymentId);
    Map<String, Object> paid = fixture.paymentRow(paymentId);
    assertThat(paid.get("status")).as("환불 전 결제 상태").isEqualTo("SUCCESS");
    assertThat(paid.get("paid_at")).as("환불 전 paid_at").isNotNull();
    assertThat(paid.get("refunded_at")).as("환불 전 refunded_at").isNull();
    assertThat(fixture.reservationStatus(r.reservationId())).as("환불 전 예약 상태").isEqualTo("CONFIRMED");
    assertThat(fixture.holdStatus(r.holdId())).as("환불 전 HOLD 상태").isEqualTo("CONFIRMED");
    assertThat(seatStatus(r.showtimeId(), r.seatId())).as("환불 전 좌석 상태").isEqualTo("RESERVED");

    // 환불
    MvcResult refund = mockMvc.perform(authorized(post("/payments/" + paymentId + "/refund"), r.accessToken()))
      .andReturn();
    JsonNode refundData = successData(refund, 200, "환불");
    assertThat(jsonLong(refundData, "paymentId", "환불 응답 paymentId")).as("환불 응답 paymentId").isEqualTo(paymentId);
    assertThat(refundData.path("status").asText()).as("환불 응답 status").isEqualTo("REFUNDED");
    assertThat(refundData.has("refundedAt")).as("환불 응답 refundedAt 필드").isTrue();
    assertThat(refundData.get("refundedAt").isNull()).as("환불 응답 refundedAt non-null").isFalse();

    // 환불 후: 새 JDBC 조회
    Map<String, Object> refunded = fixture.paymentRow(paymentId);
    assertThat(refunded.get("status")).as("결제 상태").isEqualTo("REFUNDED");
    assertThat(refunded.get("refunded_at")).as("refunded_at").isNotNull();
    assertThat(fixture.reservationStatus(r.reservationId())).as("예약 상태").isEqualTo("CANCELLED");
    assertThat(holdIdOfReservation(r.reservationId())).as("예약에 연결된 HOLD").isEqualTo(r.holdId());
    assertThat(fixture.holdStatus(r.holdId())).as("HOLD 상태").isEqualTo("REFUNDED");
    assertThat(seatStatus(r.showtimeId(), r.seatId())).as("같은 회차·좌석 상태").isEqualTo("AVAILABLE");
  }

  // ===================== 공통 경로 =====================

  /**
   * 예약까지 진행한 결과 (다음 요청에 넘길 값)
   */
  private record Reserved(String accessToken, Long showtimeId, Long seatId, Long holdId, Long reservationId) {
  }

  /**
   * 로그인 → 대기열 진입 → 대기 상태 확인 → 입장 처리 → 입장 허용 확인 → 좌석 선점 → 예약 생성
   * - 호출하는 테스트마다 자기 회원·좌석으로 처음부터 수행한다
   */
  private Reserved loginQueueHoldReserve() throws Exception {
    // 준비: 로그인 가능한 회원(실행마다 생성한 평문 비밀번호를 BCrypt로 저장), 공연·회차·좌석 (AVAILABLE)
    String email = "t0252-" + UUID.randomUUID() + "@test.com";
    String rawPassword = UUID.randomUUID().toString();
    Member member = memberRepository.save(new Member(email, "tester", passwordEncoder.encode(rawPassword)));
    memberId = member.getId();
    SeatRef seat = fixture.seat(ShowtimeSeatStatus.AVAILABLE);
    showtimeSeatId = seat.showtimeSeatId();
    eventId = jdbcTemplate.queryForObject("select event_id from showtime where id = ?", Long.class, seat.showtimeId());

    // C1 로그인
    MvcResult login = mockMvc.perform(post("/auth/login")
        .contentType(MediaType.APPLICATION_JSON)
        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", rawPassword))))
      .andReturn();
    JsonNode loginData = successData(login, 200, "로그인");
    assertThat(loginData.path("accessToken").isTextual()).as("accessToken 문자열").isTrue();
    assertThat(loginData.path("refreshToken").isTextual()).as("refreshToken 문자열").isTrue();
    String accessToken = loginData.path("accessToken").asText();
    assertThat(jwtProvider.getMemberId(accessToken)).as("토큰의 회원 = 로그인 회원").isEqualTo(memberId);

    // C2 대기열 진입
    MvcResult enter = mockMvc.perform(authorized(post("/queue/enter"), accessToken)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"eventId\":" + eventId + "}"))
      .andReturn();
    assertThat(jsonLong(successData(enter, 200, "대기열 진입"), "rank", "진입 순번")).as("진입 순번").isEqualTo(1L);

    // C3 대기 상태 확인
    JsonNode waiting = queueStatus(accessToken, "대기 상태");
    assertThat(waiting.path("admitted").isBoolean()).as("대기 중 admitted JSON boolean").isTrue();
    assertThat(waiting.path("admitted").booleanValue()).as("대기 중 admitted").isFalse();
    assertThat(jsonLong(waiting, "rank", "대기 순번")).as("대기 순번").isEqualTo(1L);
    assertThat(waiting.path("reEnterType").isNull()).as("대기 중 reEnterType null").isTrue();

    // C4 입장 처리 (스케줄러가 위임하는 실제 입장 처리 코드, 지정 이벤트만 처리)
    queueService.admitTopMembers(eventId);

    // C5 입장 허용 확인
    JsonNode admitted = queueStatus(accessToken, "입장 허용");
    assertThat(admitted.path("admitted").isBoolean()).as("입장 후 admitted JSON boolean").isTrue();
    assertThat(admitted.path("admitted").booleanValue()).as("입장 후 admitted").isTrue();
    assertThat(jsonLong(admitted, "rank", "입장 후 rank")).as("입장 후 rank").isEqualTo(0L);

    // C6 좌석 선점
    MvcResult hold = mockMvc.perform(authorized(post("/showtimes/" + seat.showtimeId() + "/hold"), accessToken)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"seatId\":" + seat.seatId() + ",\"memberId\":" + memberId + "}"))
      .andReturn();
    JsonNode holdData = successData(hold, 201, "좌석 선점");
    long holdId = jsonLong(holdData, "holdId", "holdId");
    assertThat(jsonLong(holdData, "showtimeId", "선점 회차")).as("선점 회차").isEqualTo(seat.showtimeId());
    assertThat(jsonLong(holdData, "seatId", "선점 좌석")).as("선점 좌석").isEqualTo(seat.seatId());
    assertThat(holdData.path("status").asText()).as("선점 후 좌석 상태").isEqualTo("HELD");
    assertHoldOwnedByTest(holdId, seat);

    // C7 예약 생성
    MvcResult reserve = mockMvc.perform(authorized(post("/holds/" + holdId + "/reserve"), accessToken)
        .header("Idempotency-Key", fixture.idempotencyKey(RESERVATION_PREFIX)))
      .andReturn();
    JsonNode reserveData = successData(reserve, 201, "예약 생성");
    long reservationId = jsonLong(reserveData, "reservationId", "reservationId");
    assertThat(jsonLong(reserveData, "holdId", "예약 HOLD")).as("예약 HOLD").isEqualTo(holdId);
    assertThat(jsonLong(reserveData, "showtimeId", "예약 회차")).as("예약 회차").isEqualTo(seat.showtimeId());
    assertThat(jsonLong(reserveData, "seatId", "예약 좌석")).as("예약 좌석").isEqualTo(seat.seatId());
    assertThat(jsonLong(reserveData, "memberId", "예약 회원")).as("예약 회원").isEqualTo(memberId);
    assertThat(reserveData.path("seatStatus").asText()).as("예약 시 좌석 상태").isEqualTo("HELD");
    assertThat(reserveData.path("holdStatus").asText()).as("예약 시 HOLD 상태").isEqualTo("ACTIVE");
    assertReservationOwnedByTest(reservationId, holdId, seat);
    assertThat(fixture.reservationStatus(reservationId)).as("예약 DB 상태").isEqualTo("PENDING");

    return new Reserved(accessToken, seat.showtimeId(), seat.seatId(), holdId, reservationId);
  }

  // ===================== DB 관계 검증 =====================

  /**
   * 응답 holdId가 이 테스트의 회원·회차좌석에 대해 생성된 유일한 HOLD인지 확인
   */
  private void assertHoldOwnedByTest(long holdId, SeatRef seat) {
    Map<String, Object> row = jdbcTemplate.queryForMap(
      "select h.member_id, h.showtime_seat_id, ss.showtime_id, ss.seat_id "
        + "from holds h join showtime_seat ss on h.showtime_seat_id = ss.id where h.id = ?", holdId);
    assertThat(((Number) row.get("member_id")).longValue()).as("HOLD DB 회원").isEqualTo(memberId);
    assertThat(((Number) row.get("showtime_seat_id")).longValue()).as("HOLD DB 회차좌석").isEqualTo(seat.showtimeSeatId());
    assertThat(((Number) row.get("showtime_id")).longValue()).as("HOLD 회차좌석의 회차").isEqualTo(seat.showtimeId());
    assertThat(((Number) row.get("seat_id")).longValue()).as("HOLD 회차좌석의 좌석").isEqualTo(seat.seatId());
    assertThat(jdbcTemplate.queryForList("select id from holds where showtime_seat_id = ?", Long.class, seat.showtimeSeatId()))
      .as("테스트 회차좌석의 HOLD").containsExactly(holdId);
  }

  /**
   * 응답 reservationId가 이 테스트의 회원·HOLD·회차좌석으로 생성된 유일한 예약인지 확인
   */
  private void assertReservationOwnedByTest(long reservationId, long holdId, SeatRef seat) {
    Map<String, Object> row = jdbcTemplate.queryForMap(
      "select hold_id, member_id, showtime_id, seat_id from reservations where id = ?", reservationId);
    assertThat(((Number) row.get("hold_id")).longValue()).as("예약 DB HOLD").isEqualTo(holdId);
    assertThat(((Number) row.get("member_id")).longValue()).as("예약 DB 회원").isEqualTo(memberId);
    assertThat(((Number) row.get("showtime_id")).longValue()).as("예약 DB 회차").isEqualTo(seat.showtimeId());
    assertThat(((Number) row.get("seat_id")).longValue()).as("예약 DB 좌석").isEqualTo(seat.seatId());
    assertThat(ownReservationIds()).as("테스트 회원·회차좌석의 예약 = 응답 reservationId").containsExactly(reservationId);
  }

  /**
   * 이 테스트의 회원·회차좌석으로 DB에서 찾은 예약 ID (응답 값을 쓰지 않는다)
   */
  private List<Long> ownReservationIds() {
    return jdbcTemplate.queryForList(
      "select r.id from reservations r join holds h on r.hold_id = h.id "
        + "where h.showtime_seat_id = ? and h.member_id = ? and r.member_id = ? order by r.id",
      Long.class, showtimeSeatId, memberId, memberId);
  }

  /**
   * StringRedisTemplate·RedissonClient가 이 클래스 전용 Redis 컨테이너에 연결됐는지 확인
   * - 컨테이너 안 redis-cli로 쓴 임의 값을 두 클라이언트로 읽는다
   */
  private void assertRedisIsolated() throws Exception {
    String key = "t0252:isolation:" + UUID.randomUUID();
    String token = UUID.randomUUID().toString();
    ExecResult set = REDIS.execInContainer("redis-cli", "SET", key, token);
    assertThat(set.getExitCode()).as("전용 Redis marker 기록").isZero();
    try {
      assertThat(stringRedisTemplate.opsForValue().get(key)).as("StringRedisTemplate 연결 대상 = 전용 Redis").isEqualTo(token);
      assertThat(redissonClient.<String>getBucket(key, StringCodec.INSTANCE).get())
        .as("RedissonClient 연결 대상 = 전용 Redis").isEqualTo(token);
    } finally {
      stringRedisTemplate.delete(key);
    }
  }

  // ===================== helpers =====================

  private static MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder builder, String accessToken) {
    return builder.header("Authorization", "Bearer " + accessToken);
  }

  private JsonNode queueStatus(String accessToken, String label) throws Exception {
    MvcResult result = mockMvc.perform(authorized(get("/queue/status").param("eventId", String.valueOf(eventId)), accessToken))
      .andReturn();
    return successData(result, 200, label);
  }

  /**
   * HTTP 상태와 success=true를 단언하고 data 노드를 반환한다
   */
  private JsonNode successData(MvcResult result, int expectedStatus, String label) throws Exception {
    // 응답 본문은 메시지에 싣지 않는다 (로그인 응답에 토큰이 포함될 수 있음)
    int actualStatus = result.getResponse().getStatus();
    assertThat(actualStatus).as("%s HTTP 상태 (expected=%d, actual=%d)", label, expectedStatus, actualStatus)
      .isEqualTo(expectedStatus);
    JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
    assertThat(root.path("success").booleanValue()).as("%s success", label).isTrue();
    JsonNode data = root.path("data");
    assertThat(data.isObject()).as("%s data 객체", label).isTrue();
    return data;
  }

  /**
   * 필드가 있고 JSON 정수이며 long 범위인지 단언한 뒤 값을 반환한다 (소수·문자열·null·누락은 실패)
   */
  private static long jsonLong(JsonNode parent, String field, String label) {
    JsonNode node = parent.get(field);
    assertThat(node).as("%s 필드 존재", label).isNotNull();
    assertThat(node.isIntegralNumber()).as("%s JSON 정수", label).isTrue();
    assertThat(node.canConvertToLong()).as("%s long 범위", label).isTrue();
    return node.longValue();
  }

  private Long holdIdOfReservation(Long reservationId) {
    return jdbcTemplate.queryForObject("select hold_id from reservations where id = ?", Long.class, reservationId);
  }

  private String seatStatus(Long showtimeId, Long seatId) {
    return jdbcTemplate.queryForObject(
      "select status from showtime_seat where showtime_id = ? and seat_id = ?", String.class, showtimeId, seatId);
  }
}
