# Meroppfølging backendapp

[![Build & Deploy](https://github.com/navikt/meroppfolging-backend/actions/workflows/build-and-deploy.yaml/badge.svg)](https://github.com/navikt/meroppfolging-backend/actions/workflows/build-and-deploy.yaml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.3-7F52FF?logo=kotlin&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0-6DB33F?logo=springboot&logoColor=white)
![Ktlint](https://img.shields.io/badge/Ktlint-code%20style-F44336)
![Kotest](https://img.shields.io/badge/Kotest-testing-7F52FF?logo=kotlin&logoColor=white)

Backend
for [meroppfolging-frontend](https://github.com/navikt/meroppfolging-frontend), [bro-frontend](https://github.com/navikt/bro-frontend), [meroppfolging-microfrontend](https://github.com/navikt/meroppfolging-microfrontend)
og [syfomodiaperson](https://github.com/navikt/syfomodiaperson). Håndterer sen oppfølging av sykmeldte,
kartleggingsspørsmål og varsling.

## Formålet med appen

Appen betjener to hovedmålgrupper:

- **Sykmeldte** — besvarer spørsmål om behov for mer oppfølging fra Nav (sen oppfølging), fyller ut kartleggingsskjema,
  og får status om sykmelding og mikrofrontend-visning.
- **Veiledere (Nav-ansatte)** — henter skjema-besvarelser og kartleggingssvar for oppfølging av sykmeldte
  via [syfomodiaperson](https://github.com/navikt/syfomodiaperson).

Appen mottar sykmeldinger og sykepengedager-informasjon via Kafka, og publiserer svar, varsler og kartleggingsdata
videre til andre tjenester.

## Arkitektur

```mermaid
graph LR
    subgraph Innbygger - TokenX
        MF[meroppfolging-frontend]
        BF[bro-frontend]
        MICRO[meroppfolging-microfrontend]
    end

    subgraph Veileder - Azure AD
        MODIA[syfomodiaperson]
    end

    MF & BF & MICRO -->|TokenX| APP[meroppfolging-backend]
    MODIA -->|Azure AD| APP
    APP -->|OBO| OPPF[isoppfolgingstilfelle]
    APP -->|OBO| TILGANG[istilgangskontroll]
    APP --> PDF[esyfo-pdfgen]
    APP -->|M2M| DOKARKIV[dokarkiv]
    APP -->|M2M| PDL[pdl-api]
    APP -->|OBO| KRR[digdir-krr-proxy]
    APP --- DB[(PostgreSQL)]
    SPDI[team-esyfo.sykepengedager-informasjon-topic] -.->|consume| APP
    SYK[teamsykmelding.ok-sykmelding] -.->|consume| APP
    KANDIDAT[teamsykefravr...kartleggingssporsmal-kandidat] -.->|consume| APP
    APP -.->|produce| SVAR[team-esyfo.sen-oppfolging-svar]
    APP -.->|produce| VARSEL[team-esyfo.sen-oppfolging-varsel]
    APP -.->|produce| KSVAR[team-esyfo.kartleggingssporsmal-svar]
    APP -.->|produce| KSVAR2[team-esyfo.kartleggingssporsmal-svar-v2]
    APP -.->|produce| VBUS[team-esyfo.varselbus]
```

## API

### Innbygger-API (TokenX)

#### Sen oppfølging (meroppfolging-frontend)

Status og innsending av svar for sykmeldte som har fått varsel om sen oppfølging.

- **GET** `/api/v2/senoppfolging/status`
- **POST** `/api/v2/senoppfolging/submitform`

#### Kartlegging (bro-frontend)

Innsending av kartleggingssvar og kandidat-status for sykmeldte som er kandidat for kartlegging.

- **POST** `/api/v1/kartleggingssporsmal`
- **GET** `/api/v1/kartleggingssporsmal/kandidat-status`

#### Sykmelding (meroppfolging-frontend)

Sjekk om bruker er i et aktivt oppfølgingstilfelle.

- **GET** `/api/v1/sykmelding/sykmeldt`

#### Mikrofrontend (meroppfolging-microfrontend)

Status for visning av meroppfølging-mikrofrontend på Min side.

- **GET** `/api/mikrofrontend/v1/status`

### Veileder-API (Azure AD)

#### Sen oppfølging (syfomodiaperson)

Hent skjemabesvarelse for en gitt person.

- **GET** `/api/v2/internad/senoppfolging/formresponse`

#### Kartlegging (syfomodiaperson)

Hent kartleggingssvar for en gitt person.

- **GET** `/api/v1/internad/kartleggingssporsmal/{uuid}`
- **GET** `/api/v1/internad/kartleggingssporsmal/kandidat/{kandidatId}/svar`

## Kafka

### Konsumerer

| Topic                                                         | Beskrivelse                               |
|---------------------------------------------------------------|-------------------------------------------|
| `teamsykmelding.ok-sykmelding`                                | Godkjente sykmeldinger                    |
| `team-esyfo.sykepengedager-informasjon-topic`                 | Informasjon om gjenstående sykepengedager |
| `teamsykefravr.ismeroppfolging-kartleggingssporsmal-kandidat` | Kandidater for kartleggingsspørsmål       |

### Produserer

| Topic                                     | Beskrivelse                                                     |
|-------------------------------------------|-----------------------------------------------------------------|
| `team-esyfo.sen-oppfolging-svar`          | Svar fra sykmeldte om oppfølgingsbehov                          |
| `team-esyfo.sen-oppfolging-varsel`        | Varsler om sen oppfølging                                       |
| `team-esyfo.kartleggingssporsmal-svar`    | Beskjed om at en sykmeldt har svart, uten selve svarene         |
| `team-esyfo.kartleggingssporsmal-svar-v2` | Hele skjemaet med svar og eventuell fritekst                    |
| `team-esyfo.varselbus`                    | Varsel-hendelser (esyfovarsel)                                  |

### Outbox for kartleggingssvar

Outbox er en kø i databasen, ikke et Kafka-topic. API-et avviser `formSnapshot` over 64 KiB med HTTP 400.

1. Backend lagrer svaret og en rad i køen i samme transaksjon.
2. Etterpå sender backend en beskjed til v1 uten å vente på bekreftelse fra Kafka.
3. En jobb henter svaret og sender det til v2. Den markerer raden som `SENT` først når Kafka bekrefter mottak.
   Ved feil prøver jobben igjen med økende ventetid, fra omtrent ett minutt til én time.

Jobben sender svar til v2 i både dev og prod. Ferdige rader slettes ikke ennå.

**Etterpublisering:** Før første deploy med `V1_24` i hvert miljø må alle pods opprette en outbox-rad for hvert nytt svar.
Ellers kan gamle pods lagre svar uten outbox-rad etter at migreringen har kjørt.
Flyway kjører migreringen én gang. Den legger svar som mangler en outbox-rad, i køen for publisering til v2.

Se [forskjellen på topicene](docs/kartleggingssvar-kafka-datamodell.md)
og [meldingsmodellen for v2](docs/kartleggingssvar-v2-meldingsmodell.md).

**Ved sletting:** Kafka kan ha mottatt svaret selv om raden ikke står som `SENT`. Vurder om mottakerne må varsles.

**Overvåking:** Alle pods måler samme kø. Bruk høyeste verdi per `message_type` for `waiting`,
`oldest_waiting_age_seconds`, `retrying` og `expired_claims`. Ta bare med pods der
`queue_snapshot_last_success_timestamp_seconds` er fra de siste minuttene. Summer derimot `messages_total`
per `result` på tvers av pods. Alle [metrikkene](src/main/kotlin/no/nav/syfo/outbox/OutboxMetrics.kt)
har prefikset `meroppfolging_backend_outbox_`.

## Utvikling

Prosjektet bruker [mise](https://mise.jdx.dev/) for oppgaveautomatisering:

```bash
mise install            # Installer verktøy
mise tasks              # Vis tilgjengelige oppgaver
```

### Journalføring

Journalføringsjobben forsøker svar uten journalpost-ID på nytt ved neste kjøring.
`kartlegging_journalforing_failed` viser om feilen oppsto under PDF-generering,
kall til Dokarkiv eller lagring av journalpost-ID. Loggen beholder tekniske
unntakstyper og stackposisjoner, men ikke svarinnhold, identifikatorer eller rå
response-body. HTTP-status ligger i `upstream_status`. PDF-klientens eksisterende
HTTP-feillogg beholdes i tillegg til journalføringsfeilen; forbindelsesbrudd gir
bare journalføringshendelsen. Dokarkivs ferdigstilte 409-svar behandles fortsatt
som vellykket, mens øvrige feil lar journalpost-ID forbli usatt.

`esyfo-logger` 0.3.0 normaliserer unntakskategorier og HTTP-status og avgrenser
årsakskjeden. Appen beholder eksisterende SLF4J/Logstash-oppsett og eier den trygge
stackvisningen, siden biblioteket ikke fjerner private data fra exceptionmeldinger.

## For Nav-ansatte

Interne henvendelser kan sendes via Slack til **team-esyfo** i
kanalen [#esyfo](https://nav-it.slack.com/archives/esyfo).
