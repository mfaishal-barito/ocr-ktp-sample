# Return OCR results in the upload response

Both endpoints wait for the Azure analysis and return the result in the upload response. Callers can try the local demo with one request and avoid managing a job ID, at the cost of waiting through Azure processing. A batch accepts up to five images and has a separate analysis deadline for each image.
