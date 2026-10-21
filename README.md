# VaxTrack

An Android Jetpack Compose starter app for recording a child's vaccination history and viewing a country-aware schedule for India, Germany, and the USA.

## Included

- Country-aware schedule screens for India, Germany, and the USA.
- A dashboard that shows progress and the next unrecorded dose.
- Local on-device persistence for country preference and recorded doses.
- Schedule and records tabs, with a clear record-a-dose flow.
- A built-in medical-safety reminder to check current official guidance.

## Schedule sources

The app's timeline is a planning interface, not a clinical decision engine. Before distribution, schedule data should be maintained as a versioned content feed and reviewed by qualified country-specific clinical advisors.

- India: Ministry of Health & Family Welfare National Immunization Schedule: https://www.mohfw.gov.in/sites/default/files/Unit2NationalImmunizationSchedule.pdf
- Germany: Robert Koch Institute / STIKO Impfkalender 2026: https://www.rki.de/DE/Themen/Infektionskrankheiten/Impfen/Impfkalender/impfkalender-node.html
- USA: CDC Child and Adolescent Immunization Schedule: https://www.cdc.gov/vaccines/hcp/imz-schedules/child-adolescent-age-compliant.html

The initial information architecture also uses the shared Wikipedia overview: https://en.wikipedia.org/wiki/Vaccination_schedule
