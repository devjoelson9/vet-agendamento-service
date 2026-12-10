package br.com.vet.agendamento.integration;

import br.com.vet.agendamento.application.gateway.AnimalInfo;
import br.com.vet.agendamento.application.gateway.TutorInfo;
import br.com.vet.agendamento.infrastructure.integration.IdentidadeClient;
import com.jayway.jsonpath.JsonPath;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integração 1: AgendamentoController + filtros JWT + AgendamentoService +
 * DisponibilidadeService + repositórios JPA + migrations Flyway + PostgreSQL
 * real (Testcontainers).
 *
 * <p>O único colaborador substituído é o cliente HTTP do
 * vet-identidade-service, que vira um stub local: a validação de tutor ativo e
 * de vínculo tutor-animal é regra de outro microsserviço e não deve depender de
 * rede durante o teste. Todo o restante (REST, segurança, regras de agenda e
 * persistência) é exercitado de ponta a ponta.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AgendamentoIntegrationTest {

    private static final String JWT_SECRET = "chave-de-teste-integracao-maisvet-agendamento-0123456789";
    private static final long VETERINARIO_ID = 10L;
    private static final long TUTOR_ID = 1L;
    private static final long ANIMAL_ID = 5L;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("vet_agendamento")
            .withUsername("vet")
            .withPassword("vet");

    @DynamicPropertySource
    static void configurarInfraestrutura(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("jwt.secret", () -> JWT_SECRET);
        // Evita que o listener RabbitMQ tente abrir conexão com um broker real.
        registry.add("spring.rabbitmq.listener.simple.auto-startup", () -> "false");
        registry.add("spring.rabbitmq.listener.direct.auto-startup", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private IdentidadeClient identidadeClient;

    private String tokenAdmin;
    private String tokenRecepcionista;
    private LocalDate proximaSegunda;

    @BeforeEach
    void prepararCenario() {
        jdbcTemplate.execute("DELETE FROM agendamento");
        jdbcTemplate.execute("DELETE FROM disponibilidade");

        when(identidadeClient.buscarTutor(TUTOR_ID))
                .thenReturn(new TutorInfo(TUTOR_ID, 100L, "Ana Tutor", "ATIVO"));
        when(identidadeClient.buscarAnimalDoTutor(TUTOR_ID, ANIMAL_ID))
                .thenReturn(new AnimalInfo(ANIMAL_ID, TUTOR_ID, "Rex"));

        tokenAdmin = token("admin@maisvet.com", "ADMIN");
        tokenRecepcionista = token("recepcao@maisvet.com", "RECEPCIONISTA");

        LocalDate data = LocalDate.now().plusWeeks(1);
        while (data.getDayOfWeek() != DayOfWeek.MONDAY) {
            data = data.plusDays(1);
        }
        proximaSegunda = data;
    }

    @Test
    @DisplayName("Fluxo completo: disponibilidade, agendamento, conflito, cancelamento, check-in e fila de espera")
    void fluxoCompletoDeAgendamento() throws Exception {
        // Passo 1: cadastro da disponibilidade semanal do veterinário (ADMIN)
        mockMvc.perform(post("/api/v1/disponibilidades")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenAdmin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "veterinarioId": %d,
                                  "diaSemana": "SEGUNDA",
                                  "horaInicio": "08:00:00",
                                  "horaFim": "12:00:00",
                                  "duracaoConsulta": 30
                                }
                                """.formatted(VETERINARIO_ID)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.duracaoConsulta").value(30));

        assertThat(contar("disponibilidade")).isEqualTo(1);

        // Passo 2: agendamento às 09:00 criado como AGENDADO, com fim calculado (09:30)
        MvcResult criado = mockMvc.perform(post("/api/v1/agendamentos")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(agendamentoRequest("09:00:00")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("AGENDADO"))
                .andExpect(jsonPath("$.tutorId").value(TUTOR_ID))
                .andExpect(jsonPath("$.animalId").value(ANIMAL_ID))
                .andExpect(jsonPath("$.horaInicio").value("09:00:00"))
                .andExpect(jsonPath("$.horaFim").value("09:30:00"))
                .andReturn();

        long primeiroId = idDoCorpo(criado);
        assertThat(contar("agendamento")).isEqualTo(1);

        // Passo 3: sobreposição na agenda do veterinário é bloqueada (RN07) -> 409
        mockMvc.perform(post("/api/v1/agendamentos")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(agendamentoRequest("09:00:00")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("O veterinário já possui um agendamento nesse horário"));

        assertThat(contar("agendamento")).isEqualTo(1);

        // Passo 4: cancelamento libera o horário (RN08) e permite reagendar
        mockMvc.perform(delete("/api/v1/agendamentos/{id}", primeiroId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista)))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/agendamentos/{id}", primeiroId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELADO"));

        MvcResult reagendado = mockMvc.perform(post("/api/v1/agendamentos")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(agendamentoRequest("09:00:00")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("AGENDADO"))
                .andReturn();

        long segundoId = idDoCorpo(reagendado);
        assertThat(segundoId).isNotEqualTo(primeiroId);
        assertThat(contar("agendamento")).isEqualTo(2);

        // Passo 5: check-in grava o horário (RN10) e coloca na fila de espera (RF13)
        mockMvc.perform(post("/api/v1/agendamentos/{id}/check-in", segundoId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AGUARDANDO_ATENDIMENTO"))
                .andExpect(jsonPath("$.horarioCheckin").isNotEmpty());

        String horarioCheckin = jdbcTemplate.queryForObject(
                "SELECT horario_checkin FROM agendamento WHERE id = ?", String.class, segundoId);
        assertThat(horarioCheckin).isNotNull();

        mockMvc.perform(get("/api/v1/agendamentos/fila-espera")
                        .param("veterinarioId", String.valueOf(VETERINARIO_ID))
                        .param("data", proximaSegunda.toString())
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(segundoId))
                .andExpect(jsonPath("$[0].status").value("AGUARDANDO_ATENDIMENTO"));
    }

    @Test
    @DisplayName("Disponibilidade sobreposta no mesmo dia e intervalo retorna 409")
    void deveBloquearDisponibilidadeSobreposta() throws Exception {
        String request = """
                {
                  "veterinarioId": %d,
                  "diaSemana": "SEGUNDA",
                  "horaInicio": "08:00:00",
                  "horaFim": "12:00:00",
                  "duracaoConsulta": 30
                }
                """.formatted(VETERINARIO_ID);

        mockMvc.perform(post("/api/v1/disponibilidades")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenAdmin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/disponibilidades")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenAdmin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request.replace("08:00:00", "09:00:00").replace("12:00:00", "13:00:00")))
                .andExpect(status().isConflict());

        assertThat(contar("disponibilidade")).isEqualTo(1);
    }

    @Test
    @DisplayName("Horário fora da disponibilidade do veterinário é rejeitado com 400")
    void deveRejeitarHorarioForaDaDisponibilidade() throws Exception {
        mockMvc.perform(post("/api/v1/disponibilidades")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenAdmin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "veterinarioId": %d,
                                  "diaSemana": "SEGUNDA",
                                  "horaInicio": "08:00:00",
                                  "horaFim": "12:00:00",
                                  "duracaoConsulta": 30
                                }
                                """.formatted(VETERINARIO_ID)))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/agendamentos")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(agendamentoRequest("13:00:00")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message")
                        .value("O horário informado não está dentro da disponibilidade do veterinário"));

        assertThat(contar("agendamento")).isZero();
    }

    @Test
    @DisplayName("Check-in de agendamento cancelado é rejeitado com 400")
    void deveRejeitarCheckInDeAgendamentoCancelado() throws Exception {
        mockMvc.perform(post("/api/v1/disponibilidades")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenAdmin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "veterinarioId": %d,
                                  "diaSemana": "SEGUNDA",
                                  "horaInicio": "08:00:00",
                                  "horaFim": "12:00:00",
                                  "duracaoConsulta": 30
                                }
                                """.formatted(VETERINARIO_ID)))
                .andExpect(status().isCreated());

        MvcResult criado = mockMvc.perform(post("/api/v1/agendamentos")
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(agendamentoRequest("10:00:00")))
                .andExpect(status().isCreated())
                .andReturn();

        long id = idDoCorpo(criado);

        mockMvc.perform(delete("/api/v1/agendamentos/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista)))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/v1/agendamentos/{id}/check-in", id)
                        .header(HttpHeaders.AUTHORIZATION, bearer(tokenRecepcionista)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message")
                        .value("Somente agendamentos com status AGENDADO podem realizar check-in"));
    }

    @Test
    @DisplayName("Requisição sem JWT é barrada pelo filtro de segurança com 401")
    void deveExigirTokenJwt() throws Exception {
        mockMvc.perform(post("/api/v1/agendamentos")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(agendamentoRequest("09:00:00")))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(401));

        assertThat(contar("agendamento")).isZero();
    }

    private String agendamentoRequest(String horaInicio) {
        return """
                {
                  "tutorId": %d,
                  "animalId": %d,
                  "veterinarioId": %d,
                  "data": "%s",
                  "horaInicio": "%s"
                }
                """.formatted(TUTOR_ID, ANIMAL_ID, VETERINARIO_ID, proximaSegunda, horaInicio);
    }

    private int contar(String tabela) {
        Integer total = jdbcTemplate.queryForObject("SELECT count(*) FROM " + tabela, Integer.class);
        return total == null ? 0 : total;
    }

    private long idDoCorpo(MvcResult result) throws Exception {
        Number id = JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id");
        return id.longValue();
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }

    private String token(String email, String role) {
        SecretKey chave = Keys.hmacShaKeyFor(JWT_SECRET.getBytes(StandardCharsets.UTF_8));
        return Jwts.builder()
                .subject(email)
                .claim("roles", List.of(role))
                .claim("type", "access")
                .issuedAt(new Date())
                .expiration(Date.from(java.time.Instant.now().plus(2, ChronoUnit.HOURS)))
                .signWith(chave, Jwts.SIG.HS256)
                .compact();
    }
}
