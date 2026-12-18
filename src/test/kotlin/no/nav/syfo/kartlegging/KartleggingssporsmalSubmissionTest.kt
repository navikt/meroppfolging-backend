package no.nav.syfo.kartlegging

import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import no.nav.syfo.LocalApplication
import no.nav.syfo.auth.TokenValidator
import no.nav.syfo.auth.getFnr
import no.nav.syfo.exception.GlobalExceptionHandler
import no.nav.syfo.kartlegging.database.KandidatDAO
import no.nav.syfo.kartlegging.database.KartleggingssporsmalDAO
import no.nav.syfo.kartlegging.domain.KandidatStatus
import no.nav.syfo.kartlegging.domain.KartleggingssporsmalKandidat
import no.nav.syfo.kartlegging.domain.KartleggingssporsmalRequest
import no.nav.syfo.kartlegging.domain.formsnapshot.FormSnapshot
import no.nav.syfo.kartlegging.domain.formsnapshot.FormSnapshotFieldOption
import no.nav.syfo.kartlegging.domain.formsnapshot.RadioGroupFieldSnapshot
import no.nav.syfo.kartlegging.kafka.KartleggingssvarEvent
import no.nav.syfo.kartlegging.kafka.KartleggingssvarKafkaProducer
import no.nav.syfo.kartlegging.outbox.KARTLEGGINGSSVAR_MESSAGE_TYPE
import no.nav.syfo.kartlegging.service.KandidatService
import no.nav.syfo.kartlegging.service.KartleggingssporsmalService
import no.nav.syfo.outbox.OutboxDAO
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.test.context.EmbeddedKafka
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

@EmbeddedKafka
@TestConfiguration
@SpringBootTest(classes = [LocalApplication::class])
@ApplyExtension(SpringExtension::class)
class KartleggingssporsmalSubmissionTest : DescribeSpec() {
    @Autowired
    private lateinit var kartleggingssporsmalDAO: KartleggingssporsmalDAO

    @Autowired
    private lateinit var outboxDAO: OutboxDAO

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var dataSource: DataSource

    @Autowired
    private lateinit var jsonMapper: JsonMapper

    init {
        val fnr = "12345678910"
        val currentTopicProducer = mockk<KartleggingssvarKafkaProducer>()
        val tokenValidatorMock = mockk<TokenValidator>(relaxed = true)
        val kandidatDAO = mockk<KandidatDAO>()
        val kandidat = KartleggingssporsmalKandidat(
            kandidatId = UUID.randomUUID(),
            personIdent = fnr,
            status = KandidatStatus.KANDIDAT,
            skjemavariant = "FLERVALG_V1",
            createdAt = Instant.now(),
        )
        val request = KartleggingssporsmalRequest(
            FormSnapshot(
                formIdentifier = "kartlegging-test-form",
                formSemanticVersion = "1.0.0",
                formSnapshotVersion = "1",
                fieldSnapshots = listOf(
                    RadioGroupFieldSnapshot(
                        fieldId = "hvorSannsynligTilbakeTilJobben",
                        label = "Label",
                        options = listOf(
                            FormSnapshotFieldOption("opt1", "Option 1", wasSelected = true),
                            FormSnapshotFieldOption("opt2", "Option 2", wasSelected = false),
                        ),
                    ),
                ),
            ),
        )

        fun controller() = KartleggingssporsmalControllerV1(
            broFrontendClientId = "bro-frontend-client-id",
            tokenValidationContextHolder = mockk(),
            kartleggingssporsmalService = KartleggingssporsmalService(
                kartleggingssporsmalDAO,
                currentTopicProducer,
                mockk(),
                mockk(),
                outboxDAO,
                transactionTemplate,
            ),
            kandidatService = KandidatService(kandidatDAO),
            metric = mockk(relaxed = true),
        ).apply { tokenValidator = tokenValidatorMock }

        fun isCommitted(svarId: UUID): Boolean = dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT count(*) FROM KARTLEGGINGSPORSMAL WHERE uuid = ?").use { statement ->
                statement.setObject(1, svarId)
                statement.executeQuery().use { it.next() && it.getInt(1) == 1 }
            }
        }

        fun count(table: String) = jdbcTemplate.queryForObject("SELECT count(*) FROM $table", Int::class.java)

        fun claimableSvarIds() = outboxDAO
            .claim(KARTLEGGINGSSVAR_MESSAGE_TYPE, Instant.now(), 10, Duration.ofMinutes(5))
            .map { it.externalRef }

        beforeTest {
            clearAllMocks()
            jdbcTemplate.execute("TRUNCATE TABLE outbox")
            jdbcTemplate.execute("TRUNCATE TABLE KARTLEGGINGSPORSMAL CASCADE")
            every { tokenValidatorMock.validateTokenXClaims().getFnr() } returns fnr
            every { kandidatDAO.findKandidatByFnr(fnr) } returns kandidat
        }

        describe("POST /api/v1/kartleggingssporsmal") {
            it("stores the answer with an outbox row and publishes to the current topic after commit") {
                val committedAtPublish = mutableListOf<Boolean>()
                every { currentTopicProducer.publishResponse(any()) } answers {
                    committedAtPublish += isCommitted(firstArg<KartleggingssvarEvent>().svarId)
                }

                val persisted = controller().postKartleggingssporsmal(request).body!!

                kartleggingssporsmalDAO.getKartleggingssporsmalByUuid(persisted.uuid) shouldBe persisted
                claimableSvarIds() shouldContainExactly listOf(persisted.uuid.toString())
                committedAtPublish shouldContainExactly listOf(true)
            }

            it("responds with 500 and stores or publishes nothing when the outbox insert fails") {
                val mockMvc = MockMvcBuilders.standaloneSetup(controller())
                    .setControllerAdvice(GlobalExceptionHandler())
                    .setMessageConverters(JacksonJsonHttpMessageConverter(jsonMapper))
                    .build()
                jdbcTemplate.execute("ALTER TABLE outbox ADD CONSTRAINT reject_all_rows CHECK (false) NOT VALID")
                val result = try {
                    mockMvc.post("/api/v1/kartleggingssporsmal") {
                        contentType = MediaType.APPLICATION_JSON
                        content = jsonMapper.writeValueAsString(request)
                    }.andExpect {
                        status { isInternalServerError() }
                    }.andReturn()
                } finally {
                    jdbcTemplate.execute("ALTER TABLE outbox DROP CONSTRAINT reject_all_rows")
                }

                result.resolvedException.shouldBeInstanceOf<DataAccessException>()
                count("KARTLEGGINGSPORSMAL") shouldBe 0
                count("outbox") shouldBe 0
                verify(exactly = 0) { currentTopicProducer.publishResponse(any()) }
            }
        }
    }
}
