# KTP OCR

This demo reads the printed information on the front of an Indonesian identity card.

## Language

**KTP (Kartu Tanda Penduduk)**  
An Indonesian identity card. The front displays the holder's **NIK** and other printed identity information.

**NIK (Nomor Induk Kependudukan)**  
The 16-digit population identification number printed on a **KTP**.

**KTP extraction**  
The set of named fields read from the image of one **KTP**. Unreadable or absent fields have no value.

**Master data** is the set of approved values for Agama, Status Perkawinan, and Jenis Kelamin in a **KTP extraction**.

**Partial extraction**  
A **KTP extraction** from a recognizably KTP-like image with one or more unreadable or absent fields.

**Batch extraction**  
A group of **KTP extractions** for separately supplied card images, with an outcome for each image in the order received.

**OCR method** is the Azure API version, analysis model, and features used for a **KTP extraction**.

**Ground truth** is the set of field values and confirmed absences transcribed from a **KTP** image for comparison with a **KTP extraction**.

**Field error** is a wrong or missing value in a **KTP extraction** for a field with a verified value in the **ground truth**.

**Field error rate** is the percentage of verified values for a field in the **ground truth** that result in a **field error**.

**Overall field accuracy** is the percentage of verified values in the **ground truth** that the **KTP extraction** gets right across all cards. Each value counts equally, and the calculation excludes confirmed absences and unverified fields.

**Ambiguous field** means a field on a **KTP** with multiple plausible readings and insufficient evidence to choose one.
