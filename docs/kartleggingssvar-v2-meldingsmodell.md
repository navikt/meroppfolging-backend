# Kartleggingssvar på Kafka: v2

Når [workflowen](../.github/workflows/kartleggingssporsmal-svar-v2-topic.yaml) kjører, deployer den
`team-esyfo.kartleggingssporsmal-svar-v2` til [dev](../nais/topics/kartleggingssporsmalsvar-v2-dev.yaml).
På `main` deployer den også til prod. DVH og iSyfo har lesetilgang i begge miljøer.
[Outbox-jobben](../README.md#outbox-for-kartleggingssvar) publiserer svarene.

**Bruk bare syntetiske data i dev.** Topicet beholder meldingene uten tidsgrense.
Ikke logg meldingene. De inneholder personident, helseopplysninger og eventuell fritekst.

## Eksempel

V2 har alltid de [fire feltene fra v1](kartleggingssvar-kafka-datamodell.md) og et `formSnapshot`-objekt.
Backend sender skjemaet slik det er lagret. Eksemplet viser to spørsmål med forkortede tekster.

```json
{
  "svarId": "c4e2a9d1-3f6b-4e87-a0d5-9b1c7e3f2a68",
  "kandidatId": "5b8f0c2e-7d41-4a9e-b3f6-2c9d1e8a7f40",
  "personident": "00000000000",
  "createdAt": "2026-11-20T12:19:17.123456Z",
  "formSnapshot": {
    "formIdentifier": "kartleggingssporsmal_FLERVALG_FRITEKST_V2",
    "formSemanticVersion": "2.0.0",
    "formSnapshotVersion": "1.0.0",
    "fieldSnapshots": [
      {
        "fieldId": "tilbakeTilJobbenHvorSannsynligFlervalg",
        "fieldType": "RADIO_GROUP",
        "label": "…",
        "description": "…",
        "sectionId": null,
        "wasRequired": true,
        "options": [
          { "optionId": "1a", "optionLabel": "…", "wasSelected": false },
          { "optionId": "1b", "optionLabel": "…", "wasSelected": false },
          { "optionId": "1c", "optionLabel": "…", "wasSelected": true }
        ]
      },
      {
        "fieldId": "tilbakeTilJobbenUsikkerBegrunnelse",
        "fieldType": "TEXT",
        "label": "…",
        "description": null,
        "sectionId": null,
        "wasRequired": false,
        "value": "…"
      }
    ],
    "sections": null
  }
}
```

## Slik leser du `formSnapshot`

`formIdentifier` angir skjemavarianten. `formSemanticVersion` gjelder skjemaet, mens `formSnapshotVersion`
gjelder formatet. `fieldSnapshots` viser spørsmålene i den rekkefølgen personen så dem.
I eksemplet utløste valget `1c` et valgfritt fritekstfelt.

| `fieldType` | Slik finner du svaret |
|---|---|
| `RADIO_GROUP` | Finn alternativet med `wasSelected: true` i `options`. Valgfrie spørsmål kan stå ubesvart. |
| `TEXT` | Les `value` som tekst. Den kan være tom. |
| `CHECKBOX` | Les alle alternativene med `wasSelected: true` i `options`. |
| `CHECKBOX_SINGLE` | Les `value` som `true` eller `false`. Feltet har ikke `wasRequired`. |

Bare `wasRequired: true` betyr obligatorisk. For spørsmål som støtter `wasRequired`, er standardverdien `true`.
`description`, `sectionId` og `sections` kan være `null`. Se [skjemamodellen](../src/main/kotlin/no/nav/syfo/kartlegging/domain/formsnapshot/FormSnapshot.kt).

## Levering og endringer

- Samme svar kan komme flere ganger. Fjern duplikater med Kafka-nøkkelen `svarId`. Bruk `createdAt` for å sortere etter lagringstid.
- Jobben avbryter sendingen hvis svaret mangler ved oppslag. Sletting etter oppslaget stopper ikke nødvendigvis sendingen.
  Vi sender ingen oppdateringer eller slettemeldinger.
- Etterpublisering av eldre svar starter når Flyway har kjørt `V1_24` i det aktuelle miljøet.
  Eldre svar kan ha `formIdentifier` lik `kartleggingsporsmal` (én «s») og `formSemanticVersion` lik `1.0.0`.
- Ignorer ukjente felt og håndter nye skjemavarianter, versjoner og felttyper. Hvis vi fjerner et felt eller endrer typen, må vi bruke et nytt topic.
