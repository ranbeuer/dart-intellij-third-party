<!--* freshness: { reviewed: '2026-10-25' } *-->

# marker

## Overview

Gutter line markers for Dart editors.

## Interface

- `DartMethodLineMarkerProvider`: draws method separator lines from PSI.
- `LspInheritanceLineMarkerProvider`: draws downward Dart inheritance markers when
  experimental LSP is enabled and the open file supports document symbols and type
  hierarchy. Member markers additionally use implementation requests; members
  of Dart classes and mixins are queried only when the container has subtypes.
- `DartServerImplementationsMarkerProvider`: legacy downward fallback from
  `DartServerData` when LSP does not own the applicable kind of marker.
- `DartServerOverrideMarkerProvider`: draws "overrides/implements" markers
  from `DartServerData` override data supplied by the analysis server.

## Invariants

- Only one provider owns a downward marker. Empty results do not enable fallback.
  Files with more than the upstream limit of 200 eligible symbols are skipped
  without per-symbol requests or legacy fallback. The cap does not count all PSI elements.
- The legacy providers show nothing until the analysis server has sent data for the file.

## Side Effects

- None.

## Verification

- `DartLspInheritanceMarkersTest` (in `com.jetbrains.lang.dart.lsp`)
- `DartServerImplementationsMarkerProviderTest`,
  `DartServerOverrideMarkerProviderTest` (in `com.jetbrains.dart.analysisServer`)
