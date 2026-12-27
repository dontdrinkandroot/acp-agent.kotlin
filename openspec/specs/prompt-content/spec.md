# prompt-content Specification

## Purpose

Defines how the content blocks a client sends with `session/prompt` reach the model: which
blocks are forwarded, which degrade to placeholders, and how an empty prompt is represented.

## Requirements

### Requirement: Text content reaches the model unchanged
Text blocks of a prompt SHALL be forwarded as input text. Runs of consecutive text blocks
SHALL be joined into one text part, separated by newlines; text interrupted by a multimodal
block SHALL continue as a new part after it.

#### Scenario: Plain text prompt
- **WHEN** the client sends one text block
- **THEN** the model request carries that text as a single input part

#### Scenario: Text around an image stays ordered
- **WHEN** the prompt is text, image, text
- **THEN** the request carries two text parts around the image part, in that order

### Requirement: Image blocks are forwarded only to image-capable models
An image block SHALL be forwarded as a base64 data URI when the selected model lists image
input among its modalities, using `image/png` when the block carries no mime type. A recognised
raster image (PNG, JPEG, GIF, WebP by magic bytes) SHALL pass through the image normalisation;
other or undecodable data SHALL be forwarded unchanged. Otherwise the block SHALL degrade to a
text placeholder stating that the selected model does not support image input.

#### Scenario: Image to an image model
- **WHEN** the prompt carries an image block and the model supports image input
- **THEN** the request carries `data:<mime>;base64,<data>`

#### Scenario: Default mime type
- **WHEN** an image block carries no mime type
- **THEN** the data URI uses `image/png`

#### Scenario: Image to a text-only model
- **WHEN** the selected model does not list image input
- **THEN** the block becomes a text placeholder naming the omission, so the model knows content was dropped

#### Scenario: An oversized prompt image is normalised

- **WHEN** the prompt carries a 1000x5000 PNG and the model lists image input
- **THEN** the request carries the normalised tiles and the dimensions/tile hint, not the original image

#### Scenario: Unrecognised image data is forwarded unchanged

- **WHEN** the prompt image data lacks a recognised raster signature
- **THEN** the request carries the data URI unchanged

### Requirement: Embedded resources are inlined, binary and audio content degrade

A text resource block SHALL be inlined as `Resource <uri>:\n<text>`. A PDF blob resource SHALL
follow the media gate: an `input_file` part when the model lists file input, locally
rasterised page images (first 5 pages) when it lists only image input, otherwise a placeholder
naming the omitted content. Any other blob resource SHALL become a placeholder naming the
omitted content, and an audio block a placeholder stating that audio is not supported.

#### Scenario: Text resource inlined
- **WHEN** the prompt carries a text resource block
- **THEN** the request carries the resource URI followed by its full text

#### Scenario: Binary resource placeholder

- **WHEN** the prompt carries a non-PDF blob resource
- **THEN** the request carries a placeholder naming the URI, not the bytes

#### Scenario: A PDF blob to a file-capable model

- **WHEN** the prompt carries an `application/pdf` blob resource and the model lists file input
- **THEN** the request carries an `input_file` part with a file name and the data URI

#### Scenario: The file name names the blob source

- **WHEN** the request carries a PDF blob as an `input_file` part
- **THEN** `filename` carries the blob URI's path, so a replay rebuilds the resource link

#### Scenario: A PDF blob to an image-only model

- **WHEN** the prompt carries an `application/pdf` blob resource and the model lists image input only
- **THEN** the pages are rasterised locally and carried as image parts through the image normalisation

#### Scenario: A PDF blob over the page cap

- **WHEN** the prompt carries a 20-page `application/pdf` blob and the model lists image input only
- **THEN** the first 5 pages are rasterised and the text names the page count and the omitted pages 6-20

#### Scenario: A PDF blob to a text-only model

- **WHEN** the prompt carries an `application/pdf` blob resource and the model lists neither modality
- **THEN** the request carries a placeholder naming the URI, not the bytes

#### Scenario: Audio placeholder
- **WHEN** the prompt carries an audio block
- **THEN** the request carries a placeholder stating that audio is not supported

### Requirement: Resource links render as markdown links
A resource link block SHALL render as `[<title or name>](<uri>)`, falling back to the bare
URI when neither a title nor a name is given.

#### Scenario: Link with a title
- **WHEN** the prompt carries a resource link with a title
- **THEN** the request text carries `[<title>](<uri>)`

#### Scenario: Link without a label
- **WHEN** the resource link has no title and no name
- **THEN** the request text carries the URI alone

### Requirement: An empty prompt is represented explicitly
A prompt that yields no content part at all SHALL be represented to the model as
`(empty message)`.

#### Scenario: Empty prompt
- **WHEN** the client sends a prompt whose blocks produce no part
- **THEN** the request carries `(empty message)`

### Requirement: An unusable PDF blob degrades to a placeholder

A PDF blob resource that cannot be delivered - unreadable, encrypted or over the media cap -
SHALL degrade to a placeholder naming the URI and the cause instead of failing the prompt.
Other blob types SHALL keep their existing placeholder.

#### Scenario: An undeliverable PDF blob becomes a placeholder

- **WHEN** the prompt carries a PDF blob that is corrupt, encrypted or over the media cap
- **THEN** the request carries a placeholder naming the URI and the cause, not the bytes and not a failed prompt
