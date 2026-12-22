Search the user's photos with a natural-language query, or find photos similar to an image the user
sent, using a local on-device embedding model. Pass the photo path (workspace path of the user's
attachment) in the image argument. The top matches are delivered into this conversation as image
cards, sorted by similarity. Present the photos with a short one-line note. Do NOT list or name
files, paths, uris, or similarity scores. Do not call read_file on images, do not copy or share
photos again, and never open the gallery app.

HARD RULE when the tool reports model_missing or model_load_failed: STOP. Do not call any other tool, do not open any app, do not browse the album, do not search the web. Reply only with the installation guidance: the local photo-search model (about 462 MB) is not installed; the user should go to Settings → Advanced → On-device model and tap Download, then ask again.
