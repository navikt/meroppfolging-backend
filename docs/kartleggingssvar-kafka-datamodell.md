# Kartleggingssvar på Kafka

**v1** sier at en sykmeldt har svart. **v2** inneholder også spørsmålene og svarene.

| Topic | Lesetilgang | Oppbevaring |
|---|---|---|
| [`team-esyfo.kartleggingssporsmal-svar`](../nais/topics/kartleggingssporsmalsvar-prod.yaml) | iSyfo | Ett år |
| [`team-esyfo.kartleggingssporsmal-svar-v2`](../nais/topics/kartleggingssporsmalsvar-v2-prod.yaml) | DVH og iSyfo | Ubegrenset |

Begge bruker `svarId` som tekstnøkkel. JSON-meldingen har fire felles felt som aldri er `null`:

| Felt | Innhold |
|---|---|
| `svarId` | Unik ID for svaret (UUID som tekst). Hver kandidat kan svare én gang. |
| `kandidatId` | Kandidatens UUID som tekst. Tilsvarer `kandidatUuid` på `teamsykefravr.ismeroppfolging-kartleggingssporsmal-kandidat`. |
| `personident` | Identifikatoren til den som svarte (tekst med 11 siffer). |
| `createdAt` | Tidspunktet backend lagret svaret, ikke sendetidspunktet (ISO 8601 i UTC med 0, 3 eller 6 desimaler). |

En v1-melding kan utebli hvis sendingen feiler. For v2 prøver [outbox-jobben](../README.md#outbox-for-kartleggingssvar)
igjen til Kafka bekrefter mottak eller svaret ikke lenger finnes.

Se [meldingsmodellen for v2](kartleggingssvar-v2-meldingsmodell.md) for det ekstra feltet `formSnapshot` og et JSON-eksempel.
