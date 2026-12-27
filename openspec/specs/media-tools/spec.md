# media-tools Specification

## Purpose

Defines the multimodal tool results: how a tool result carries images and files to the model,
how `read_image` and `read_pdf` read local media under the file tools' policy, how images and
PDF pages are normalised (area budget, tiling, caps, hints), and the strict capability gates
that refuse instead of falling back to a parser or OCR.

## Requirements

### Requirement: A tool result can carry media to the model

A tool result with media SHALL reach the model as a multimodal tool output: `function_call_output.output`
becomes an array of input content parts - an `input_text` part for the result text followed by
an `input_image` or `input_file` part per delivered media item. A result without media SHALL
keep its plain string `output` unchanged.

#### Scenario: An image result reaches the model

- **WHEN** a tool result carries an image and the selected model lists image input
- **THEN** the request's `function_call_output.output` is an array holding an `input_text` part and an `input_image`
  data URI

#### Scenario: A file result reaches the model

- **WHEN** a tool result carries a PDF and the selected model lists file input
- **THEN** the array holds an `input_text` part and an `input_file` part with a file name and a
  `data:application/pdf;base64,...` `file_data`

#### Scenario: A text-only result keeps the plain string

- **WHEN** a tool result carries no media
- **THEN** `function_call_output.output` is a plain string, byte-identical to the text-only contract

### Requirement: Media in the model input degrades to a placeholder without the matching modality

An image part in the model input SHALL be replaced by a text placeholder when the selected
model does not list image input, and a file part by a text placeholder when it does not list
file input - in user messages and tool outputs alike. The item's text parts SHALL stay.

#### Scenario: A history image is omitted for a text-only model

- **WHEN** a history item carries an image and the selected model does not list image input
- **THEN** the request carries a text placeholder naming the omission and no image part

#### Scenario: A history file is omitted for a model without file input

- **WHEN** a history item carries an `input_file` and the selected model does not list file input
- **THEN** the request carries a text placeholder naming the omission and no file part

#### Scenario: The item's text survives the degradation

- **WHEN** a media-bearing tool output is degraded
- **THEN** its text parts still reach the model in order

#### Scenario: A supported model gets the media untouched

- **WHEN** the selected model lists the part's modality
- **THEN** the part is sent unchanged

### Requirement: read_image reads a local image and refuses non-vision models

`read_image` SHALL read a local file under the media tools' path policy, identify the image
format by content (PNG, JPEG, GIF, WebP) and deliver the image whenever the selected model
lists image input. When the model does not list image input, the call SHALL fail naming the
model and the missing modality, without reading the media and without a fallback.

#### Scenario: An image reaches an image-capable model

- **WHEN** `read_image` is called and the selected model lists image input
- **THEN** the tool result carries the normalised image and the result text names the file and its dimensions

#### Scenario: A non-vision model is refused

- **WHEN** the selected model does not list image input
- **THEN** the call fails naming the model and that it does not accept image input, and delivers no media

#### Scenario: The format comes from content, not the extension

- **WHEN** a PNG is named `.txt` or a text file is named `.png`
- **THEN** the content decides: the image is read, a non-image fails naming the supported formats

#### Scenario: A missing or non-regular file fails

- **WHEN** the path does not exist or is not a regular file
- **THEN** the call fails naming the path

### Requirement: The media tools share the file tools' path policy and are read-only

`read_image` and `read_pdf` SHALL resolve a relative path against the session cwd, refuse an
excluded path naming the deciding rule without reading, and take the same permission decision
as `read_file`: prompt-free inside the cwd or a readable or writable tier, a permission
request or the configured refusal outside every tier. Both tools SHALL read locally (never
through the client filesystem proxy), be offered in every mode and never mutate a file.

#### Scenario: A relative path resolves inside the session directory

- **WHEN** `read_image` is called with a relative path
- **THEN** the file inside the session cwd is read

#### Scenario: A media read stays local

- **WHEN** `read_image` or `read_pdf` reads a file and the client offers the filesystem proxy
- **THEN** the client filesystem proxy is not called

#### Scenario: An excluded path is refused without reading

- **WHEN** `read_image` or `read_pdf` names an excluded file
- **THEN** the call fails naming the rule (and, for a project rule, its origin), with no media delivered and no
  permission prompt

#### Scenario: An unlisted path follows the configured policy

- **WHEN** the path lies outside the cwd and every tier
- **THEN** the call asks, or is refused naming the configuration key when `unlistedPaths` is `deny`

#### Scenario: A media read runs in plan mode

- **WHEN** `read_image` or `read_pdf` is called while the session runs in plan mode for an in-project path
- **THEN** the call is offered and runs without a permission prompt

### Requirement: An image is normalised to an area budget with tiling for extreme shapes

Each delivered image SHALL fit a 2,000,000-pixel area budget and a 2,000-pixel edge cap; a
rasterised PDF page SHALL use 144 dpi (2 px per point) as its original resolution. An image
already within both SHALL be delivered unchanged. When fitting into the cap would lose more
than a quarter of the deliverable area, the image SHALL be split into full-resolution tiles
along its long edge, at most 8; more needed tiles scale it down. No delivered image SHALL
exceed 5 MiB of base64.

#### Scenario: A small image is delivered unchanged

- **WHEN** the image is within the area budget and the edge cap
- **THEN** its original bytes and media type are delivered without re-encoding

#### Scenario: A large image is scaled into the budget

- **WHEN** the image exceeds the area budget or the edge cap and does not qualify for tiling
- **THEN** it is scaled down to fit both, and the hint names the original and delivered dimensions

#### Scenario: A narrow tall receipt is tiled

- **WHEN** a 600x6000 image is read
- **THEN** it is delivered as three full-resolution 600x2000 tiles, one image part each

#### Scenario: A moderately shaped image is not tiled

- **WHEN** a 4000x3000 image is read
- **THEN** it is scaled into the budget instead of being tiled

#### Scenario: Tiling is capped at eight tiles

- **WHEN** an extreme strip would need more than eight full-resolution tiles
- **THEN** the image is scaled down until eight tiles suffice

#### Scenario: The base64 cap is enforced

- **WHEN** a normalised image would exceed 5 MiB of base64
- **THEN** it is re-encoded or downscaled until it fits

#### Scenario: The hint names dimensions and tiles

- **WHEN** a tiled image is delivered
- **THEN** the result text names the original dimensions, the tile size and each tile's index and count

#### Scenario: A rasterised PDF page follows the normalisation

- **WHEN** a page's box fits the edge cap only by losing more than a quarter of its deliverable area
- **THEN** the page is rendered at 144 dpi and delivered as strips of at most 2,000 px and at most 8

### Requirement: read_pdf delivers a PDF natively, by local rasterisation, or refuses

`read_pdf` SHALL read a local PDF (`%PDF-` signature) under the media tools' path policy and
deliver it as one `input_file` part when the selected model lists file input, otherwise as
locally rasterised page images when it lists image input, otherwise fail naming the model and
the missing modalities. No PDF SHALL ever be passed to an OCR or text-extraction engine.

#### Scenario: A file-capable model gets the PDF natively

- **WHEN** `read_pdf` reads a PDF and the selected model lists file input
- **THEN** the tool result carries one `input_file` part with the file name and a `data:application/pdf;base64,...`
  `file_data`, the whole file

#### Scenario: An image-only model gets page images

- **WHEN** the selected model lists image input but not file input
- **THEN** each selected page is rendered locally and delivered as one or more `input_image` parts through the image
  normalisation

#### Scenario: A model with neither modality is refused

- **WHEN** the selected model lists neither file nor image input
- **THEN** the call fails naming the model and both missing modalities, and delivers no media

#### Scenario: A non-PDF is refused

- **WHEN** the file content lacks the `%PDF-` signature
- **THEN** the call fails naming the path and the expected format

### Requirement: PDF page selection bounds the rasterised delivery

Rasterised delivery SHALL render at most 5 pages per call (a page yields one or more image
parts after normalisation): without a `pages` argument the first 5 pages are delivered, with
`pages` (ranges such as `1-3,5`) that selection. The result text SHALL name the page count and
any omitted pages. The native path delivers the whole file and SHALL state that page selection
does not apply to it.

#### Scenario: Default cap and hint

- **WHEN** a 20-page PDF is read for an image-only model without `pages`
- **THEN** pages 1-5 are delivered as images and the hint names the total of 20 and the omitted pages 6-20

#### Scenario: An explicit selection

- **WHEN** `pages` is `3-5,8`
- **THEN** exactly pages 3, 4, 5 and 8 are delivered, in order

#### Scenario: A selection outside the bounds is refused

- **WHEN** `pages` names a page beyond the document or more than 5 pages
- **THEN** the call fails naming the document's page count or the limit

#### Scenario: A split page counts as one page

- **WHEN** an extreme page shape is split into strips
- **THEN** it counts as one of the 5 rendered pages and its strips are delivered as image parts

#### Scenario: The native path ignores page selection

- **WHEN** the model lists file input and `pages` is given
- **THEN** the whole file is delivered and the result states that page selection applies to rasterised delivery only

### Requirement: Oversized, encrypted or corrupt PDFs fail naming the path

A PDF exceeding the delivery cap (10 MiB raw native, 50 MiB as a raster source), encrypted,
or unreadable SHALL fail naming the path and the cause instead of delivering a partial or
garbled document.

#### Scenario: Above the native cap

- **WHEN** a 12 MiB PDF is read for a file-capable model
- **THEN** the call fails naming the path and the 10 MiB cap

#### Scenario: Above the raster source cap

- **WHEN** a 60 MiB PDF is read for an image-only model
- **THEN** the call fails naming the path and the 50 MiB cap

#### Scenario: An encrypted PDF is refused

- **WHEN** the PDF requires a password
- **THEN** the call fails naming the path

#### Scenario: A corrupt PDF is refused

- **WHEN** the PDF cannot be parsed
- **THEN** the call fails naming the path and the cause
