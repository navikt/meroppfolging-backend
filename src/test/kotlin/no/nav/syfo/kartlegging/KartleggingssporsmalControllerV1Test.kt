package no.nav.syfo.kartlegging

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.mockk.CapturingSlot
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import no.nav.security.token.support.core.context.TokenValidationContextHolder
import no.nav.syfo.auth.TokenValidator
import no.nav.syfo.auth.getFnr
import no.nav.syfo.dokarkiv.DokarkivClient
import no.nav.syfo.kartlegging.database.KandidatDAO
import no.nav.syfo.kartlegging.database.KartleggingssporsmalDAO
import no.nav.syfo.kartlegging.domain.KandidatStatus
import no.nav.syfo.kartlegging.domain.Kartleggingssporsmal
import no.nav.syfo.kartlegging.domain.KartleggingssporsmalKandidat
import no.nav.syfo.kartlegging.domain.KartleggingssporsmalRequest
import no.nav.syfo.kartlegging.domain.PersistedKartleggingssporsmal
import no.nav.syfo.kartlegging.domain.formsnapshot.FormSnapshot
import no.nav.syfo.kartlegging.domain.formsnapshot.FormSnapshotFieldOption
import no.nav.syfo.kartlegging.domain.formsnapshot.RadioGroupFieldSnapshot
import no.nav.syfo.kartlegging.domain.formsnapshot.TextFieldSnapshot
import no.nav.syfo.kartlegging.domain.formsnapshot.toJsonString
import no.nav.syfo.kartlegging.exception.InvalidFormException
import no.nav.syfo.kartlegging.exception.KartleggingAlreadyRespondedException
import no.nav.syfo.kartlegging.kafka.KartleggingssvarKafkaProducer
import no.nav.syfo.kartlegging.service.KandidatService
import no.nav.syfo.kartlegging.service.KartleggingssporsmalService
import no.nav.syfo.metric.Metric
import no.nav.syfo.pdfgen.PdfgenService
import org.springframework.http.HttpStatus
import org.springframework.transaction.support.TransactionOperations
import java.time.Instant
import java.util.UUID

private fun validFormSnapshot() = FormSnapshot(
    formIdentifier = "kartlegging-test-form",
    formSemanticVersion = "1.0.0",
    formSnapshotVersion = "1",
    fieldSnapshots = listOf(
        "hvorSannsynligTilbakeTilJobben",
        "samarbeidOgRelasjonTilArbeidsgiver",
        "naarTilbakeTilJobben",
    ).map { fieldId ->
        RadioGroupFieldSnapshot(
            fieldId = fieldId,
            label = "Label",
            options = listOf(
                FormSnapshotFieldOption("opt1", "Option 1", wasSelected = true),
                FormSnapshotFieldOption("opt2", "Option 2", wasSelected = false),
            ),
        )
    },
)

private fun formSnapshotWithFreeText(text: String) = validFormSnapshot().let {
    it.copy(fieldSnapshots = it.fieldSnapshots + TextFieldSnapshot("fritekst", "Label", value = text))
}

// Free text pads the serialized form snapshot to exactly [bytes] bytes.
private fun formSnapshotOfSize(bytes: Int): FormSnapshot {
    val padding = bytes - formSnapshotWithFreeText("").toJsonString().toByteArray().size
    return formSnapshotWithFreeText("a".repeat(padding)).also { check(it.toJsonString().toByteArray().size == bytes) }
}

class KartleggingssporsmalControllerV1Test :
    DescribeSpec({
        val tokenValidationContextHolder = mockk<TokenValidationContextHolder>(relaxed = true)
        val tokenValidator = mockk<TokenValidator>(relaxed = true)
        val kartleggingssporsmalDAO = mockk<KartleggingssporsmalDAO>(relaxed = true)
        val kandidatDAO = mockk<KandidatDAO>(relaxed = true)
        val kafkaProducer = mockk<KartleggingssvarKafkaProducer>(relaxed = true)
        val pdfgenService = mockk<PdfgenService>(relaxed = true)
        val dokarkivClient = mockk<DokarkivClient>(relaxed = true)
        val kartleggingssporsmalService = KartleggingssporsmalService(
            kartleggingssporsmalDAO,
            kafkaProducer,
            pdfgenService,
            dokarkivClient,
            mockk(relaxed = true),
            TransactionOperations.withoutTransaction(),
        )
        val kandidatService = KandidatService(kandidatDAO)
        val metric = mockk<Metric>(relaxed = true)

        val controller =
            KartleggingssporsmalControllerV1(
                broFrontendClientId = "broFrontendClientId",
                tokenValidationContextHolder = tokenValidationContextHolder,
                kartleggingssporsmalService = kartleggingssporsmalService,
                kandidatService = kandidatService,
                metric = metric,
            ).apply {
                this.tokenValidator = tokenValidator
            }

        val fnr = "12345678910"
        val kandidatId = UUID.randomUUID()

        beforeTest {
            clearAllMocks()
            every { tokenValidator.validateTokenXClaims().getFnr() } returns fnr
            every { kartleggingssporsmalDAO.getLatestKartleggingssporsmalByKandidatId(any()) } returns null
            every { kandidatDAO.findKandidatByFnr(fnr) } returns KartleggingssporsmalKandidat(
                kandidatId = kandidatId,
                personIdent = fnr,
                status = KandidatStatus.KANDIDAT,
                skjemavariant = "FLERVALG_V1",
                createdAt = Instant.now(),
            )
        }

        describe("POST /api/v1/kartleggingssporsmal") {
            it("returns 200 OK and persists dto matching request body") {
                val formSnapshot = FormSnapshot(
                    formIdentifier = "kartlegging-test-form",
                    formSemanticVersion = "1.0.0",
                    formSnapshotVersion = "1",
                    fieldSnapshots = listOf(
                        RadioGroupFieldSnapshot(
                            fieldId = "hvorSannsynligTilbakeTilJobben",
                            label = "Label 1",
                            options = listOf(
                                FormSnapshotFieldOption("opt1", "Option 1", wasSelected = true),
                                FormSnapshotFieldOption("opt2", "Option 2", wasSelected = false),
                            ),
                        ),
                        RadioGroupFieldSnapshot(
                            fieldId = "samarbeidOgRelasjonTilArbeidsgiver",
                            label = "Label 2",
                            options = listOf(
                                FormSnapshotFieldOption("opt1", "Option 1", wasSelected = true),
                                FormSnapshotFieldOption("opt2", "Option 2", wasSelected = false),
                            ),
                        ),
                        RadioGroupFieldSnapshot(
                            fieldId = "naarTilbakeTilJobben",
                            label = "Label 3",
                            options = listOf(
                                FormSnapshotFieldOption("opt1", "Option 1", wasSelected = true),
                                FormSnapshotFieldOption("opt2", "Option 2", wasSelected = false),
                            ),
                        ),
                    ),
                )
                val request = KartleggingssporsmalRequest(formSnapshot = formSnapshot)

                val response = controller.postKartleggingssporsmal(request)

                response.statusCode shouldBe HttpStatus.OK

                val persistedSlot: CapturingSlot<Kartleggingssporsmal> = slot()
                verify(exactly = 1) {
                    kartleggingssporsmalDAO.persistKartleggingssporsmal(capture(persistedSlot), any())
                }
                verify(exactly = 1) { kafkaProducer.publishResponse(any()) }

                persistedSlot.captured.fnr shouldBe fnr
                persistedSlot.captured.formSnapshot shouldBe formSnapshot
            }
            it(
                "returns 400 InvalidFormException if form contains required RadioGroupFieldSnapshot with no option selected"
            ) {
                val formSnapshot = FormSnapshot(
                    formIdentifier = "kartlegging-test-form",
                    formSemanticVersion = "1.0.0",
                    formSnapshotVersion = "1",
                    fieldSnapshots = listOf(
                        RadioGroupFieldSnapshot(
                            fieldId = "hvorSannsynligTilbakeTilJobben",
                            label = "Label 1",
                            options = listOf(
                                FormSnapshotFieldOption("opt1", "Option 1", wasSelected = true),
                                FormSnapshotFieldOption("opt2", "Option 2", wasSelected = false),
                            ),
                        ),
                        RadioGroupFieldSnapshot(
                            fieldId = "samarbeidOgRelasjonTilArbeidsgiver",
                            label = "Label 2",
                            options = listOf(
                                FormSnapshotFieldOption("opt1", "Option 1", wasSelected = true),
                                FormSnapshotFieldOption("opt2", "Option 2", wasSelected = false),
                            ),
                        ),
                        RadioGroupFieldSnapshot(
                            fieldId = "naarTilbakeTilJobben",
                            label = "Label 3",
                            options = listOf(
                                // No option selected
                                FormSnapshotFieldOption("opt1", "Option 1", wasSelected = false),
                                FormSnapshotFieldOption("opt2", "Option 2", wasSelected = false),
                            ),
                        ),
                    ),
                )
                val request = KartleggingssporsmalRequest(formSnapshot = formSnapshot)

                shouldThrow<InvalidFormException> {
                    controller.postKartleggingssporsmal(request)
                }
            }
            it("returns 400 InvalidFormException and does not persist if the form snapshot is larger than 64 KB") {
                // "ø" takes 2 bytes, so the snapshot has fewer characters than the limit but more bytes.
                val formSnapshot = formSnapshotWithFreeText("ø".repeat(33 * 1024))
                check(formSnapshot.toJsonString().length < 64 * 1024)
                val request = KartleggingssporsmalRequest(formSnapshot = formSnapshot)

                shouldThrow<InvalidFormException> {
                    controller.postKartleggingssporsmal(request)
                }

                verify(exactly = 0) { kartleggingssporsmalDAO.persistKartleggingssporsmal(any(), any()) }
            }
            it("accepts a form snapshot of exactly 64 KB") {
                val request = KartleggingssporsmalRequest(formSnapshot = formSnapshotOfSize(64 * 1024))

                controller.postKartleggingssporsmal(request).statusCode shouldBe HttpStatus.OK
            }
            it("throws KartleggingAlreadyRespondedException and does not persist if kandidat has already responded") {
                every { kartleggingssporsmalDAO.getLatestKartleggingssporsmalByKandidatId(kandidatId) } returns
                    PersistedKartleggingssporsmal(
                        uuid = UUID.randomUUID(),
                        fnr = fnr,
                        kandidatId = kandidatId,
                        formSnapshot = validFormSnapshot(),
                        createdAt = Instant.now(),
                    )
                val request = KartleggingssporsmalRequest(formSnapshot = validFormSnapshot())

                shouldThrow<KartleggingAlreadyRespondedException> {
                    controller.postKartleggingssporsmal(request)
                }

                verify(exactly = 0) { kartleggingssporsmalDAO.persistKartleggingssporsmal(any(), any()) }
                verify(exactly = 0) { kafkaProducer.publishResponse(any()) }
                verify(exactly = 0) { metric.countKartleggingssporsmalSubmitted() }
            }
        }
    })
