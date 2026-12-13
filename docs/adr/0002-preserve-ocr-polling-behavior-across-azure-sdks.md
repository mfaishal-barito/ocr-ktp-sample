# Preserve OCR polling behavior across Azure SDKs

Both upload routes wait for extraction. Each image has one deadline that covers submission and polling. SDK retry defaults differ, and retrying a submission can start another billable analysis.

The app uses Form Recognizer for Azure v3.1 and Document Intelligence for v4.0. Both clients share an HTTP policy that validates the operation URL before sending the key, honors Azure's polling delay, and retries throttled polls within the image deadline. The app reads the first successful poll response for field mapping and debug logging, which also avoids another result request from Form Recognizer.
