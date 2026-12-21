package no.nav.syfo.kartlegging.database

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import no.nav.syfo.LocalApplication
import no.nav.syfo.kartlegging.domain.Kartleggingssporsmal
import no.nav.syfo.kartlegging.domain.formsnapshot.*
import no.nav.syfo.outbox.OutboxTransactions
import no.nav.syfo.whileTableIsLocked
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.dao.DuplicateKeyException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.kafka.test.context.EmbeddedKafka
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID

@EmbeddedKafka
@TestConfiguration
@SpringBootTest(classes = [LocalApplication::class])
@ApplyExtension(SpringExtension::class)
class KartleggingssporsmalDAOTest : DescribeSpec() {
    @Autowired
    private lateinit var kartleggingssporsmalDAO: KartleggingssporsmalDAO

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var namedParameterJdbcTemplate: NamedParameterJdbcTemplate

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    init {
        beforeTest {
            jdbcTemplate.execute("TRUNCATE TABLE KARTLEGGINGSPORSMAL CASCADE")
        }

        describe("KartleggingssporsmalDAO.getStoredKartleggingssporsmal") {
            it("gives up when the table is locked, so the outbox job frees the scheduler thread") {
                val dao = KartleggingssporsmalDAO(
                    namedParameterJdbcTemplate,
                    OutboxTransactions(transactionTemplate, jobQueryTimeout = Duration.ofSeconds(1)),
                )

                whileTableIsLocked(transactionTemplate, jdbcTemplate, "KARTLEGGINGSPORSMAL") {
                    shouldThrow<QueryTimeoutException> { dao.getStoredKartleggingssporsmal(UUID.randomUUID()) }
                }
            }
        }

        describe("KartleggingssporsmalDAO.persistKartleggingssporsmal") {
            it("persists a kartleggingssporsmal with correct JSON and created_at") {
                val fnr = "12345678910"
                val kandidatId = UUID.randomUUID()

                val snapshot = FormSnapshot(
                    formIdentifier = "kartlegging_skjematype",
                    formSemanticVersion = "1.0.0",
                    formSnapshotVersion = "1",
                    fieldSnapshots = listOf(
                        TextFieldSnapshot(
                            fieldId = "tekst1",
                            label = "Hva er svaret?",
                            value = "Dette er et svar"
                        ),
                        SingleCheckboxFieldSnapshot(
                            fieldId = "enkel_checkbox",
                            label = "Har du lest og forstått?",
                            value = true
                        ),
                        CheckboxFieldSnapshot(
                            fieldId = "flervalg",
                            label = "Velg det som gjelder",
                            options = listOf(
                                FormSnapshotFieldOption("opt1", "Alternativ 1", wasSelected = true),
                                FormSnapshotFieldOption("opt2", "Alternativ 2", wasSelected = false)
                            )
                        ),
                        RadioGroupFieldSnapshot(
                            fieldId = "radio",
                            label = "Velg ett",
                            options = listOf(
                                FormSnapshotFieldOption("r1", "R1", wasSelected = false),
                                FormSnapshotFieldOption("r2", "R2", wasSelected = true)
                            )
                        )
                    ),
                    sections = listOf(
                        FormSection(
                            sectionId = "seksjon1",
                            sectionTitle = "Seksjon 1"
                        )
                    )
                )

                kartleggingssporsmalDAO.persistKartleggingssporsmal(
                    Kartleggingssporsmal(
                        fnr = fnr,
                        kandidatId = kandidatId,
                        formSnapshot = snapshot
                    )
                )

                val persisted = kartleggingssporsmalDAO.getLatestKartleggingssporsmalByKandidatId(kandidatId)
                persisted!!.fnr shouldBe fnr
                persisted.kandidatId shouldBe kandidatId
                persisted.formSnapshot shouldBe snapshot
                persisted.uuid shouldNotBe null
                persisted.createdAt shouldNotBe null
            }

            it("rejects a second response for the same kandidatId even with a different fnr") {
                val kandidatId = UUID.randomUUID()
                val snapshot = FormSnapshot(
                    formIdentifier = "kartlegging_skjematype",
                    formSemanticVersion = "1.0.0",
                    formSnapshotVersion = "1",
                    fieldSnapshots = emptyList()
                )
                val persisted = kartleggingssporsmalDAO.persistKartleggingssporsmal(
                    Kartleggingssporsmal(
                        fnr = "12345678910",
                        kandidatId = kandidatId,
                        formSnapshot = snapshot
                    )
                )

                shouldThrow<DuplicateKeyException> {
                    kartleggingssporsmalDAO.persistKartleggingssporsmal(
                        Kartleggingssporsmal(
                            fnr = "10987654321",
                            kandidatId = kandidatId,
                            formSnapshot = snapshot
                        )
                    )
                }

                kartleggingssporsmalDAO.getLatestKartleggingssporsmalByKandidatId(kandidatId) shouldBe persisted
                kartleggingssporsmalDAO.getKartleggingssporsmalByUuid(persisted.uuid) shouldBe persisted
            }

            it("allows responses for different kandidatId values with the same fnr") {
                val fnr = "12345678910"
                val firstKandidatId = UUID.randomUUID()
                val secondKandidatId = UUID.randomUUID()
                val snapshot = FormSnapshot(
                    formIdentifier = "kartlegging_skjematype",
                    formSemanticVersion = "1.0.0",
                    formSnapshotVersion = "1",
                    fieldSnapshots = emptyList()
                )
                val first = kartleggingssporsmalDAO.persistKartleggingssporsmal(
                    Kartleggingssporsmal(
                        fnr = fnr,
                        kandidatId = firstKandidatId,
                        formSnapshot = snapshot
                    )
                )
                val second = kartleggingssporsmalDAO.persistKartleggingssporsmal(
                    Kartleggingssporsmal(
                        fnr = fnr,
                        kandidatId = secondKandidatId,
                        formSnapshot = snapshot
                    )
                )

                kartleggingssporsmalDAO.getLatestKartleggingssporsmalByKandidatId(firstKandidatId) shouldBe first
                kartleggingssporsmalDAO.getLatestKartleggingssporsmalByKandidatId(secondKandidatId) shouldBe second
            }
        }
        describe("KartleggingssporsmalDAO.getKartleggingssporsmalByUuid") {
            it("gets persisted kartleggingssporsmal by uuid") {
                val fnr = "12345678910"
                val kandidatId = UUID.randomUUID()

                val snapshot = FormSnapshot(
                    formIdentifier = "kartlegging_skjematype",
                    formSemanticVersion = "1.0.0",
                    formSnapshotVersion = "1",
                    fieldSnapshots = listOf(
                        TextFieldSnapshot(
                            fieldId = "tekst1",
                            label = "Hva er svaret?",
                            value = "Dette er et svar"
                        ),
                        SingleCheckboxFieldSnapshot(
                            fieldId = "enkel_checkbox",
                            label = "Har du lest og forstått?",
                            value = true
                        ),
                        CheckboxFieldSnapshot(
                            fieldId = "flervalg",
                            label = "Velg det som gjelder",
                            options = listOf(
                                FormSnapshotFieldOption("opt1", "Alternativ 1", wasSelected = true),
                                FormSnapshotFieldOption("opt2", "Alternativ 2", wasSelected = false)
                            )
                        ),
                        RadioGroupFieldSnapshot(
                            fieldId = "radio",
                            label = "Velg ett",
                            options = listOf(
                                FormSnapshotFieldOption("r1", "R1", wasSelected = false),
                                FormSnapshotFieldOption("r2", "R2", wasSelected = true)
                            )
                        )
                    ),
                    sections = listOf(
                        FormSection(
                            sectionId = "seksjon1",
                            sectionTitle = "Seksjon 1"
                        )
                    )
                )

                val persisted = kartleggingssporsmalDAO.persistKartleggingssporsmal(
                    Kartleggingssporsmal(
                        fnr = fnr,
                        kandidatId = kandidatId,
                        formSnapshot = snapshot
                    )
                )

                val fetchedByUUID = kartleggingssporsmalDAO.getKartleggingssporsmalByUuid(persisted.uuid)
                fetchedByUUID!!.fnr shouldBe fnr
                fetchedByUUID.kandidatId shouldBe kandidatId
                fetchedByUUID.formSnapshot shouldBe snapshot
                fetchedByUUID.uuid shouldNotBe null
                fetchedByUUID.createdAt shouldNotBe null
            }
        }
    }
}
