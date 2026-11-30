# Architecture

This document explains how the parts of the plugin work together. All classes are in
`src/main/java/de/kumpewo/autohotkey/`; every class has a Javadoc comment describing its purpose. All
extensions are registered in `src/main/resources/META-INF/plugin.xml`.

## Overview

```
                 Ahk.flex ──JFlex──> _AhkLexer ──> AhkLexerAdapter
                                                       │ tokens
                 Ahk.bnf ──Grammar-Kit──> AhkParser <──┘ (+ AhkParserUtil)
                                              │ PSI tree (AhkFile, AhkTypes, psi/*)
        ┌──────────────┬──────────────┬───────┴───────┬──────────────┬──────────────┐
   annotation/    completion/    navigation/      formatter/    documentation/   structure/
   (colors,       (completion,   include/         (indent,      (quick doc,      (structure view,
    errors)        parameter      (Ctrl+B)         spacing,      external help)   breadcrumbs)
        │          info)              │            case)              │
        └────────┬───────┴────────────┴──────┬───────┘                │
           highlighting/AhkNames        types/AhkTypeDeclarations      │
           (name lists in names/*.txt)  (;@declare-type pragmas)       help/ pages
```

Shared knowledge is concentrated in a few places so that highlighting, completion, formatting and help agree:

- **Roles of names** are decided in `AhkAnnotator` (`isName`, `keywordColor`, `identifierColor`). The case
  adjustment of the formatter uses the same functions.
- **Built-in names** come from the lists in `src/main/resources/names/`, loaded by `AhkNames`.
- **Language level** (`parser/AhkLanguageLevel`: AutoHotkey v2.0 or v2.1) of a file comes from its `#Requires`,
  otherwise from the settings. Name lists, signatures, values, options and help are loaded per level
  (`AhkNames.of(element)`, `AhkCommandInfo`, `AhkHelpRepository`); the data sets of v2.1 lie in the subfolders
  `v2.1/` (see [Resources](#resources)). The parser reads the level once at the start of the file
  (`AhkParserUtil.otherVersion`); syntax of v2.1 goes through `<<requiresV21 …>>` in `Ahk.bnf`
  (`AhkParserUtil.requiresV21`): parsed at every level, but an error "Requires AutoHotkey v2.1" in v2.0, so the
  tree stays the same. `struct` stays an `IDENTIFIER` in the lexer (no level there); in v2.1
  `AhkParserUtil.structKeyword` remaps it to `KEYWORD_STRUCT` at the start of a definition (`struct Name`).
- **Function definition expressions** (v2.1, `x := f() { ... }`): the element `FUNC_EXPR` holds a normal `FUNC`
  (the fake rule `func` in `Ahk.bnf` defines the PSI of all functions, `func_def` = statement, `func_literal` = in an
  expression, name optional), so navigation, locals (`AhkLocals`: the function is a scope), parameter info and the
  formatter treat it like any function; `AhkDefinitions.isFunctionExpression` tells them apart (never a method,
  `ownerClass` is `null`). `AhkParserUtil.funcExprStart` decides by raw lookahead (name directly before `(`,
  matching `)`, then `{`; line breaks before `{` only inside brackets, `enclosed`/`inParens`; not in the head of a
  control statement, `controlHead`, unless enclosed there), `funcBody` parses the body in a fresh state (no
  parentheses, deref or head around it). `AhkFuncExprAnnotator` reports it outside v2.1 and as a whole statement.
- **Typed properties** (v2.1, `x : Int32 := 0`, `union { ... }`): only in the body of a class, which the grammar
  parses with its own rule `class_block` (element type `BLOCK` as every block, with the items `typed_decl_stmt` and
  `union_block` in addition). `typed_decl_stmt` holds `TYPED_PROPERTY` elements and normal expressions (mixed
  lines `x : Int32, y := 2`); `AhkParserUtil.typedDeclStart` decides by lookahead (name and `:` at the start or
  after a comma outside brackets, not at the end of the line, which is a label). The type (`TYPE_SPEC`) is parsed
  by `AhkParserUtil.typeExpr` as `expr` with the priority of the postfix operators (only calls, index and member
  access), so `:= initializer` is not swallowed. `AhkParserUtil.unionKeyword` remaps `union` to `KEYWORD_UNION`
  only if its block starts with a typed property (otherwise a property named `union`). `AhkDefinitions.fields`
  returns typed properties as fields (also inside union blocks). `AhkTypedPropertyAnnotator` reports v2.0 and the
  content and place of union blocks.
- **Included files** come from `AhkInclude.visibleFiles`: navigation, completion, parameter info, quick documentation,
  local variables, `@deprecated` and types all look at the file itself and these files. They are all files it includes,
  also indirectly (`allIncludedFiles`: breadth-first, cycle-safe, cached on the start file, which gives `A_ScriptDir` and
  the local Lib folder for the whole chain; what is not found that way is resolved as if the included file were the
  main script), for v2.1 files only the direct ones (`includedFiles`). Pragmas only come from a directly included
  `pragmas.ahk`.
- **Declared types** come from `AhkTypeDeclarations` (also for parameter info and help variants).
- **Visible texts** are in `messages/AhkBundle.properties` and are read with `AhkBundle.message(...)`.

## Language core

| Class | Role |
|-------|------|
| `AhkLanguage`, `AhkFileType`, `AhkFile`, `AhkIcons` | language, file type `.ahk`/`.ah2`/`.ahk2`, PSI file, file icon and interpreter icon (run configuration type; actions in `plugin.xml` use `icons/autohotkey-action.png`, the library project actions the green `icons/autohotkey-library.png` (third icon of `AutoHotkey64.exe`), the manual the plugin logo `icons/plugin.svg`) |
| `src/main/grammar/Ahk.flex` | lexer: strings, comments, hotkeys, hotstrings, continuation lines, keywords |
| `parser/AhkLexerAdapter` | wraps the generated JFlex lexer |
| `src/main/grammar/Ahk.bnf` | grammar: statements, expressions (Pratt), classes, switch, directives |
| `parser/AhkParserUtil` | external predicates and rules used by the grammar |
| `parser/AhkVersion` | evaluates `#Requires AutoHotkey ...`: language level it asks for, requirement for the interpreter |
| `parser/AhkLanguageLevel` | language level of a file (`OTHER` = v1, `V2_0`, `V2_1`), cached; `findRequires` = the deciding `#Requires`; `AhkParserUtil.languageLevel` for the parser |
| `level/` | shows the language level: `AhkLevelInfo` (level + line of the deciding `#Requires`), status bar widget `AhkLevelWidgetFactory`/`AhkLevelWidget` (`EditorBasedWidget`, updated on editor selection and PSI changes in a non-blocking read action; click = go to `#Requires` or open the settings), `AhkLevelDecorator` (`projectViewNodeDecorator`: location string `v2.1` after `.ahk` files, setting `showLevelInProjectView`) |
| `AhkResources` | loads data sets per language level: v2.0 file plus difference of the level, or a complete copy |
| `parser/AhkParserDefinition` | connects lexer, parser and PSI |
| `psi/AhkTypes` (generated), `psi/AhkElementType`, `psi/AhkTokenType` | element and token types |
| `psi/*Mixin`, `psi/AhkDefinitions`, `psi/AhkNamedElement` | hand-written behavior of PSI elements |

### Line ends

The most important design decision: the end of a line ends a statement. The lexer therefore returns `CRLF` as
a real token, and the grammar allows `CRLF*` only where AutoHotkey allows line breaks (inside brackets, after
a comma, between head and body). The only whitespace token is `WHITE_SPACE`.

Line continuations are handled in the lexer with states (`IN_CONTINUATION`, `IN_SKIP_LINES` ...): after an
operator at the end of a line, and before a line that starts with an operator, the line break becomes
whitespace and the parser never sees it. Using states instead of fields lets the editor restart the lexer at
any position. Operators that can also start a hotkey (`CONT_OPERATOR`: `+`, `|`, `=` ...) continue the previous line
unless the line is a hotkey: `CONT_HOTKEY` is the longer match and wins.

Continuation sections outside a string (`IN_CS_OPEN`, `IN_CS`, `IN_CS_LINESTART` ...): the line break before a
line that starts with `(` (no other parenthesis on it) is whitespace; `(` and `)` stay `L_PAREN`/`R_PAREN`, so the
section is parsed as a `PAREN_EXPR`; its options are a `CONTINUATION_OPTIONS` token (in `AhkTokenSets.COMMENTS`);
inside it a string may span lines up to a line starting with `)`. `AhkParserUtil.spacedWithoutLineBreak` accepts the
line break before such a `(` (`MsgBox⏎(…)` is a concatenation like `MsgBox (…)`). The formatter treats the section
as a leaf with read-only spacing before it (`AhkBlock.isContinuationSection`): its text never changes. Block
comments end at `*/` only at the start or end of a line (`atLineStart`/`atLineEnd` in `Ahk.flex`, same tokens as
before for the formatter of doc comments).

### Expressions and statements

Expressions form a Pratt hierarchy (`expr` in `Ahk.bnf`); each operator is its own PSI element (`AddExpr`,
`MemberExpr`, `ConcatExpr` ...). Implicit concatenation (`a b`) is an operator without a token; its rule checks
the whole operand by lookahead first, because a token-less operator whose operand fails would make the Pratt
loop spin forever.

There is no symbol table: `f (x)` is always a concatenation and `f(x)` a call; a command without parentheses
(`MsgBox "x"`) is recognized by the token after the name.

Every function definition is one element type `FUNC` (`fake func` in `Ahk.bnf`): a function or method as a statement
(`func_def`) and a named fat arrow function inside an expression (`arrow_func` in `ARROW_FUNC_EXPR`,
`sumfn := Sum(a, b) => a + b`). `AhkParserUtil.arrowFuncStart` checks by a linear scan of the raw tokens that `=>`
follows the matching `)`, so an ordinary call is not parsed twice.

Line continuation is mostly the lexer's job (above); two cases are left to the grammar or need a special lexer rule:
the `:` of a ternary at the end of a line (`ternary_expr` allows `CRLF*` after `COLON`, because a `:` at the end of a
line is also a label or a `case`), and a line starting with `.Name` (in `CONT_START`: member access continuing a
method chain, unlike `. ` which is a concatenation). Hotkeys for a quote key (`^+"::`) have their own lexer rule
(`HOTKEY_QUOTE`), because the general hotkey text excludes quotes.

Control structures have a head expression and a `BODY` element (block or a single statement on the next line);
`else` is its own element `ELSE_BRANCH`. The formatter relies on `BODY` for indentation.

### Error recovery

`recoverWhile` limits an error to the rest of the line. A few cases are parsed normally and only marked as
an error by an external rule in `AhkParserUtil`, so that the rest of the file stays intact:
`strayInSwitch` (statement before the first `case`) and `strayBrace` (surplus `}` at file level). Files for
another AutoHotkey version are swallowed as one `OTHER_VERSION_CODE` element (`otherVersion`).

### PSI mixins

The generated PSI classes extend hand-written mixins (`mixin=` in the grammar):

- `AhkFuncMixin`, `AhkClassMixin`, `AhkClassPropertyMixin`, `AhkLabelMixin`: name, navigation target on the name
  (`getTextOffset`), presentation in the structure view and in choosers.
- `AhkReferenceHostMixin`: lets `ref_expr`/`literal_expr` ask the registered reference contributors.
  `ASTWrapperPsiElement` does not do that by itself.
- `AhkElseBranchMixin`: the text offset of an `else` branch is the keyword, not the preceding line break.

## Highlighting and inspections (`highlighting/`, `annotation/`)

- `AhkSyntaxHighlighter` colors only what the lexer knows for sure: strings, numbers, comments, hotkeys,
  hotstrings and their replacement text. Keys are defined in `AhkColors`, defaults in `colorSchemes/AhkDefault.xml`, the settings page is
  `AhkColorSettingsPage`.
- `AhkAnnotator` does the semantic coloring on the PSI tree: keywords by token type, directives, and identifiers
  by role (free-standing name, name after the dot, nested class `Gui.Button`, `default` in a switch, loop
  subcommands, declared types).
- `AhkNames` loads the name lists (`directives`, `variables`, `classes`, `functions`, `methods`, `properties`,
  `nested-classes`, `keys`, `members`), one set per language level (`AhkNames.get(level)`,
  `AhkNames.of(element)`), on first use. The tables live outside of the extension classes because extension classes
  must not use static initialization and annotators run in parallel.
- `AhkSendKeysAnnotator` colors the keys in the replacement text of hotstrings and in string literals in the first
  argument of `Send`/`SendInput`/`SendEvent`/`SendPlay`/`ControlSend` (`{Enter}`, `^c`) and warns about
  unknown key names; the key syntax of Send is parsed by `AhkSendKeys` (raw/text mode from the hotstring options
  and the `#Hotstring` directives of the file, cached per file).
- Further annotators each check one rule: `AhkBlockBraceAnnotator` (nothing after `{`), `AhkElseBodyAnnotator`,
  `AhkBadCommentAnnotator`, `AhkDeclAnnotator` (`global` without a name), `AhkModuleAnnotator` (`#Module`/`#Import`: v2.1 only, where they
  are allowed, module name; the arguments of `#Import` are normal tokens, see `Ahk.flex`, and the element
  `IMPORT_SPEC` in the grammar), `AhkParameterOrderAnnotator`
  (mandatory parameter after an optional one outside v2.1; the syntax is the same at both levels, therefore no
  parser rule), `AhkFuncExprAnnotator` (function definition expression: v2.1 only, not a statement on its own
  except after a hotkey), `AhkTypedPropertyAnnotator` (typed property and union block: v2.1 only, union block only
  directly in a class body and only with typed properties), `AhkVersionAnnotator` with the quick fix
  `AhkAddRequiresFix`, `AhkTypeDeclarationAnnotator`. `AhkAddRequiresFix.lineFor(level)` gives the line for the
  level of the file (= default level): v2.0 `#Requires AutoHotkey v2.0`, v2.1 the version from the folder name of
  the v2.1 interpreter (`v2.1-alpha.39`), otherwise `v2.1-`. The intention `AhkAddRequiresIntention` offers the same
  `#Requires` lines anywhere in a file without `#Requires` except in the line of the hint (no double entry); its
  subclass `V1` (`#Requires AutoHotkey v1.1`, first) only when `AhkVersionDetector` says v1.
- `AhkVersionDetector`: for a file without `#Requires` it runs the syntax detection of the AutoHotkey launcher
  (`IdentifyBySyntax` from `UX/inc/identify.ahk` of the installation) through a small helper script with
  `AutoHotkeyUX.exe`, in the background, once per text and debounced; `AhkVersionAnnotator` then shows a warning with
  the fix for `#Requires AutoHotkey v1.1` first if the code looks like v1. The launcher's own `/Which` is not used,
  because it shows an error dialog when the version is unclear.
- `;@ignore-next-line`: `AhkIgnoredLines` finds the marked lines (cached per file), `AhkIgnoredLineErrorFilter`
  hides their parser errors, `AhkIgnoredLineAnnotator` colors them and warns at the marker.
- Generic syntax errors: the technical messages generated by Grammar-Kit ("<expr> expected, got 'x'") are hidden
  by `AhkSyntaxErrorFilter` and shown again as "Syntax error" by `AhkSyntaxErrorAnnotator` (on the file, so that
  an empty error element can be marked on the next character). The plugin's own parser messages from
  `AhkParserUtil` (`'case' or 'default' expected`, `Unexpected '}'`) stay; a new own message must be added to
  `AhkSyntaxErrorAnnotator.OwnMessages`.

## Type declarations (`types/`)

`AhkTypeDeclarations` parses the comment pragmas `;@declare-type`, `;@declare-auto-type`, `;@declare-private`,
`;@declare-hidden` and `;@declare-member-type` of a file and of the files named `pragmas.ahk` that it includes directly (cached until the
PSI changes, because own classes and pragmas can come from included files). It answers:

- `lookup(file, name)`: declared classes of a name and whether the declaration is explicit (no wildcard);
- `typeOf(expr)`: declared classes of the expression left of a dot (a name, `this` via `thisClass`, a member chain
  `a.b.c` via `memberType`); a name that is a class and no parameter or local variable (built-in, own, in v2.1 also
  resolved by `AhkModules`, `Module.Class`), `this` in a static member and a nested class after a class give a
  `Declared` with `classObject` (static members count; `home` = file in which a class of another module is
  resolved, `fileFor`); completion (`addMembers`) and `AhkCommandInfo.qualifierType`/`qualifierClasses` (parameter
  info, help variants) use it;
- `memberType(file, receiver, member)`: the classes of `;@declare-type Class.member as Type` (instance or static
  member, the declaration names only the member) along the hierarchy of the receiver's classes (the most derived
  declaration wins), from the file and from the file defining the own class (entries with an `owner`; `lookup` and
  `privacy` ignore them); `;@declare-member-type` gives the same entries, its members come from the PSI
  (`memberTargets`: the class-body statement of the next code line, or of the comment's own line behind code), the
  text parser only checks the class;
- `privacy(file, name)`: whether a member name is declared private (exactly or through a wildcard); `AhkAnnotator`
  uses it for member definitions, fields and names after the dot (color `AHK_PRIVATE_MEMBER`);
- `isHidden(definitionFile, name)` / `hiddenIn(definitionFile, name, useFile)`: whether `;@declare-hidden` of the
  file of a definition (or its `pragmas.ahk`) covers the name, and whether the name is therefore left out of
  completion in another file (the completion copy counts as its original); `members` and `AhkCompletionContributor`
  use it for own definitions only, never for built-in names;
- `hierarchy(file, className)`: the class and its base classes as `Level` objects (own `AhkClass` or a built-in
  class from `members.txt`);
- `members(file, declared)`: instance members along the hierarchy with their depth (for completion order); for a
  class object the static members, then the instance members of `Class` and its base classes; `nestedClasses` the
  nested classes of a class object;
- `problems(comment)`: warnings for the annotator (in a `pragmas.ahk` without "Unknown class.");
- `nameOccurrences(comment)`: the class names and members of a type pragma that are references
  (`AhkTypeNameReference`).

`AhkDeclaredProperties` parses `;@declare-own-property [static] Class.Name[(...)|[...]] [as Type]` (one member per
line, cached per file). A `Property` holds the comment, the range of the name, the class and type (spelling of the
class if known in the declaring file, as written in a `pragmas.ahk`), kind (method or property), `static` and the
parameter text. `visible(file)` gives those of the file and of all files it includes (`AhkInclude.visibleFiles`),
like definitions; `find` filters by class, name and `static`. `AhkTypeDeclarations.members`, `memberType` and
`declared` add them per hierarchy level (before the class's own members), `problems` and `nameOccurrences`
delegate to it. `navigation/AhkDeclaredPropertyTarget` (a `FakePsiElement` like `AhkFieldTarget`) is the target of a
name after the dot (`AhkDefinitionReference`), the definition for `AhkOwnDoc` (signature, type, doc comment),
`AhkCommandInfo.declaredSignature` (parameter info), Find Usages (`AhkFindUsagesProvider`, `AhkReferencesSearcher`)
and the deprecation and doc tag inspections; `AhkRenameVeto` forbids renaming it. `AhkDocComment` finds its doc
comment before the pragma comment (`documented`), and a `;@declare-own-property` line between a doc comment and a
definition ends the search (`source`), so the comment belongs to the pragma alone; `documentedDefinition` returns
the target, so `/**` + Enter, `@param` completion and checks work there too.

`annotation/AhkInspectionSuppressor` suppresses the platform inspection "Non-ASCII characters" for names in
AutoHotkey files (AutoHotkey allows non-ASCII characters in names, e.g. a `§` prefix for private members).

## Completion and parameter info (`completion/`)

- `AhkCompletionContributor` decides by the leaf at the caret: directive, string (parameter values, key names),
  directive arguments (values; for `#Include` file paths via `AhkIncludeCompletion`, which uses
  `AhkInclude.includeDirectory`/`typedDirectory`/`libraryDirectories`), hotkey (key names), name after the dot
  (members), free-standing name (built-ins, own definitions, global variables from `global` declarations via
  `AhkDefinitions.globalDeclarations` or `AhkModules.declaredVariables`, keywords), name after `global` in a function
  (the same global variables without those of the function). Own definitions hidden with `;@declare-hidden` in
  another file are left out (`AhkTypeDeclarations.hiddenIn`). It uses `AhkNames`,
  `AhkTypeDeclarations`, `AhkInclude` and `AhkKeywordCase` for the keyword spelling.
- `AhkArguments` finds the owner of the arguments at a position (call, command, directive, method call) and the
  index of the current argument.
- `AhkCommandInfo` loads `signatures.txt`, `method-signatures.txt`, `values.txt` and `options.txt` (option strings,
  with groups `@Name`; `options(...)` with the rule `Class.Method<FirstArgument>`), one set per language level, and
  builds signatures of own functions and methods from their parameter lists. A call `X(…)` of a built-in class
  without a line in `signatures.txt` gets the forms of `Call` from `method-signatures.txt` of the first class in the
  chain X, base of X … with a static `Call` in `members.txt` (`ValueError` → `Error.Call`); `Object.Call` counts only
  for `Object` itself (`File`, `Gui.Edit` stay without forms).
- `AhkParameterInfoHandler` shows the forms for the owner found by `AhkArguments`.
- `AhkTypedHandler` opens the popup after `.` and `#` (in an include line also after `<`, quotes, `\`, `/`), the parameter info after `(`, and types `%` in pairs;
  `AhkQuoteHandler` types quotes in pairs.

## Navigation (`navigation/`, `include/`)

- `AhkDefinitionReferenceContributor` attaches an `AhkDefinitionReference` to free-standing names, command
  names, names after the dot and the names after `extends`. The reference is poly-variant: it collects matching
  functions, classes and properties in the file and the files it includes. Without a definition but with a
  help page, the target is an `AhkHelpTarget`, which opens the quick documentation.
- Local variables and parameters: `psi/AhkLocals` collects per scope (function, accessor, property,
  fat-arrow function; cached per PSI modification) the parameters, `local`/`static`/`global` declarations,
  assigned names and nested functions, and resolves a name by the rules of AutoHotkey v2 (closures, static nested
  functions, assume-global). The name of a nested function is known only in the function that directly encloses
  it (`AhkLocals.nestedFunction`, `visibleNestedFunctions`, `isNestedFunction`): `AhkDefinitionReference` (free names)
  returns that function alone and otherwise never a nested one, likewise completion, parameter info
  (`AhkCommandInfo`), `@see` (`AhkOwnDoc`) and the rename conflicts. Where a free-standing name, command name or definition (parameter, `decl_item`,
  `for_vars`, `catch ... as`, `x => ...`) is local, `AhkDefinitionReferenceContributor` attaches an
  `AhkLocalReference` instead; its target `AhkLocalVariable` (a `FakePsiElement`, equal by scope and name) has a
  `LocalSearchScope` of the owning function, so `AhkReferencesSearcher` only searches there.
  `AhkRefactoringSupportProvider` allows in-place rename for it; `AhkRenameProcessor` leaves it to the platform's
  default processor. Every occurrence, also the definition, is a reference, so `setName` does nothing. The name
  after `@param` in a function's doc comment carries an `AhkDocParamReference` (provider on AutoHotkey comments;
  the searcher adds it explicitly, because the comment lies outside the function).
- `AhkTypeNameReference`: class names in `{...}` of `@param`/`@returns` and in the type pragmas (one reference per
  part of `Outer.Inner`), and the member of `;@declare-type Class.member` (field or property along the own base
  classes). Built-in classes resolve to `AhkHelpTarget`, own ones via `AhkTypeDeclarations.ownClass`; in a
  `pragmas.ahk` also via the project files that include it directly (`pragmaIncluders`, not in Lib folders).
  `AhkReferencesSearcher` adds those `pragmas.ahk` files to the searched files, `AhkRenameProcessor` leaves the
  reference ranges out of the text search in comments, `AhkDocumentationProvider.documentationElement` maps a class
  name in a comment to the class (or its help page) for *Ctrl+Q*.
- `AhkLabelReferenceContributor` / `AhkLabelReference`: targets of `goto`, `break`, `continue`.
- `AhkInclude` resolves `#Include` arguments (library folders, built-in variables, current include directory);
  `<Name>` by the language level of the file (`library`: v2.0 with the `_` rule, v2.1 own directory first and
  exact name before `Name.ahk`; standard Lib next to the interpreter of that level, `globalLibraryDirectories`
  without a level = all levels for the library "AutoHotkey Lib");
  `AhkIncludeReferenceContributor` / `AhkIncludeReference` open the file, `AhkIncludeDirectoryTarget` shows a hint
  for a directory.
- `AhkLibraryRootsProvider` registers the global Lib folders as a synthetic library, because the platform runs no
  annotators on files outside of the project and its libraries.
- `AhkReference` / `AhkReferenceContributor` are an early draft and are not registered.
- `AhkFindUsagesProvider` (`lang.findUsagesProvider`) enables Find Usages for `AhkNamedElement`s and
  `AhkFieldTarget` (which reports the AutoHotkey language for this); `AhkTargetElementEvaluator`
  (`targetElementEvaluator`) makes the name of a field in its defining statement (`x := 0`, `x : Int32`) the
  `AhkFieldTarget`, so Find Usages and Rename also work at the definition; `AhkReferencesSearcher` (`referencesSearch`)
  collects the references: in the file of the definition and the AutoHotkey files of the scope that include it
  (`AhkInclude.visibleFiles`), every reference whose targets contain the definition. No words scanner and
  no word index (it is case-sensitive).
- Go to Symbol / Go to Class: `AhkSymbols.collect` lists the definitions of a file (functions, methods, classes,
  properties, fields, labels, hotkeys, hotstrings) with name, qualified name and display text. `AhkSymbolIndex`
  (`fileBasedIndex`, keys only) maps the names to the files; validation copies are not indexed. Increase its version
  when `collect` changes. `AhkGotoSymbolContributor` (`gotoSymbolContributor`) and `AhkGotoClassContributor`
  (`gotoClassContributor`, classes only) read the names from the index and collect the elements from the files
  found; they implement `GotoClassContributor` for qualified names (`Outer.Inner.Method`). Entries are
  `AhkSymbolItem`s (a `PsiElementNavigationItem` that shows the file as location, unlike the elements' own
  presentation used by the Ctrl+B choosers). The scope (project, libraries with "Include non-project items") comes
  from the platform.
- Rename: `AhkRenameProcessor` (`renamePsiElementProcessor`) forces the preview, finds code occurrences with
  `AhkReferencesSearcher.search(..., transitive = true)` (also indirectly including v2.1 files; references there are
  checked with `AhkDefinitionReference.definitionsIn` over the file's whole include closure), adds occurrences in
  comments and strings as `NonCodeUsageInfo` in `findCollisions` (the platform's own search needs the word index)
  and reports conflicts. `setName` of the definitions and `handleElementRename` of the references replace the text
  of one leaf (`psi/AhkRenames`). `AhkNamesValidator` (`lang.namesValidator`), `AhkRefactoringSupportProvider`
  (in-place rename only for local variables), `AhkRenameHintHandler` (`renameHandler`: a hint where the platform
  finds nothing to rename, otherwise Shift+F6 silently does nothing) and `AhkRenameVeto` (help and directory targets) complete it. The searcher enumerates
  AutoHotkey files by walking the content roots and additional libraries, not through the file type index (in tests
  the index queried from the background thread did not show files of a content root added in the same run).
- `AhkHighlightUsagesHandlerFactory` (`highlightUsagesHandlerFactory`): occurrences of the name under the caret
  (automatic identifier highlighting and Ctrl+Shift+F7). Name-based like navigation: every `IDENTIFIER` with the
  same name, ignoring case (local variables: only the same variable, `AhkLocals.occurrences`; other names skip
  local variables); definitions and assignment targets are write occurrences. `highlightReferences()` is
  false, so the platform does not add its own reference search.

## Modules (`module/`, v2.1)

- `AhkModules` is the one place that knows the namespaces of AutoHotkey v2.1 modules; everything else asks it, and
  only for v2.1 files (`isActive`), so v2.0 files keep "the file and all files it includes". `regions` splits a file at
  its top-level `#Module` directives (first region `__Main`); `parts(Module)` collects the regions of a module in the
  group of its home file (the file itself plus the regions of its directly included files: the first region of an
  included file belongs to the module of the `#Include` line). `imports` parses `#Import` (`Import`, `Item`; an
  import inside a function only applies there). `resolveModule` finds the loaded module: `AHK` (built-in), a
  `#Module` of the group, `"Path:Name"`, or a module file in the search path (`searchDirectories`: folder of the
  file, folder of the module's home file, `AhkInclude.libPathDirectories` = `AhkLibPath` or user/standard library;
  `Name`, `Name\__Init.ahk`, `Name.ahk`). `exists` checks the disk for the "Module not found" error (a file need
  not be in the VFS yet).
- `resolve(context, name, finder, variables)`: own definitions of the module, then explicit imports, then wildcard
  imports (last first); `exports(module, name, ...)` for `X.Name` and `{Name}` (definitions, global variables, all
  explicit imports, wildcard imports with `Export`); `wildcardExports` for `{*}` (no `_` names, only imports with
  `Export`). A `Finder` (`AhkDefinitionReference.finder(kind, name, outer)`) gives the matching definitions of a
  whole file; `definitions` keeps those inside the module's parts. `Result.module` is set when the name stands for
  a module; `qualifierModule` uses it for `X.` and `X.Y.`. Results and caches depend on
  `PsiModificationTracker.MODIFICATION_COUNT` and `AhkSettings.LANGUAGE_LEVEL_TRACKER`.
- `AhkModuleSymbol` (`FakePsiElement`): target for names without own PSI element - `MODULE` (the name in the
  `DIRECTIVE_ARGS` of `#Module`), `ALIAS` (identifier after `as`), `VARIABLE` (first assignment or `global`
  declaration of a module variable, navigation only). Modules and aliases are definitions for
  `AhkReferencesSearcher` (Find Usages, Rename) and are found at the caret by `AhkTargetElementEvaluator`.
- `AhkModuleReferenceContributor`: `ModuleReference` on `import_module` (only `Name` in `"Path:Name"`; target the
  `#Module` symbol or the module file) and `ImportReference` on the first identifier of `import_item` (target from
  `exports`; for `AHK` the help). Both rules carry `AhkReferenceHostMixin` in the grammar.
- Users: `AhkDefinitionReference` (`moduleDefinitions`: free names and base classes by module, `X.Name` and
  `extends X.Base` by exports, `AHK.Name` = help), `AhkLocals.isFunctionOrClass`, `AhkCompletionContributor`
  (`addModuleScope`, `addModuleMembers`, `addModuleNames`, `addImportableNames`), `AhkCommandInfo`
  (`signatures(PsiElement, name)`, `moduleSignatures`), `AhkAnnotator.identifierColor` (`hiddenByModule`: built-in
  names the module defines or imports, `ownNames`; `moduleLeftOfDot`), `AhkModuleAnnotator` (checks),
  `AhkReferencesSearcher` (candidate files also import the definition's file; the transitive name check of Rename
  is skipped in files with modules), `AhkStructureViewElement`/`AhkStructureSorter` (module nodes) and
  `AhkFoldingBuilder` (module regions).
- The DBGp engine of v2.1-alpha.39 answers the *Global* context always for the module of the innermost frame
  (`-d` is ignored there) and shows a `Module` object without its exports; the debugger has no module-specific
  code.

## Help (`documentation/`)

- `AhkHelpRepository` knows which identifiers have help: the lookup files `help/lookup/docs.txt` (help shipped
  with AutoHotkey) and `help/lookup/extra.txt` (own pages), each line `word<TAB>path<TAB>anchor[<TAB>class]`
  (path relative to `help/`, anchor = `id` of a direct child of `<body>` or `<null>`). `docs.txt` is searched
  first. Per language level: for v2.1 the lines of `help/lookup/v2.1/docs.txt` replace all entries of their word,
  and the pages come from `help/v2.1/` (`Topic.root`). It loads pages as resources (path in lower case), cuts the
  page between `<body>` and the anchor,
  adds `nowrap` to short first cells of `table.info` rows (`withNowrapFirstColumn`, at most 30 characters per line;
  the popup breaks words anywhere and CSS cannot select the first column),
  replaces stylesheet links by an inline style block (CSS from `help/styles/`, a copy of the styles of the
  AutoHotkey help, so that `help/docs/` can be replaced by a new version of the help at any time) and rewrites links between
  pages to `psi_element://`.
- `AhkDocumentationProvider` decides the help key by role (`helpKey`, e.g. `Gui.Button`; in a pragma comment
  the marker without `;`, e.g. `@declare-type`, because a line starting with `;` is a comment in the lookup
  files; `documentationElement` also takes the comment when the caret is at its end), narrows several
  entries of a member with their class and the class left of the dot, and implements the quick documentation and
  the external help hooks (`handleExternal` for Shift+F1, `handleExternalLink` for the link at the bottom of
  the popup: the keys are no web addresses, so the platform shows its generic link `external_doc` and cannot
  open it itself; key `path` or `path#anchor`; entries from `extra.txt` only if `help/extra.chm`
  exists).
- `AhkExternalHelp` builds and starts the command line of the external viewer (`docs.txt`: setting or
  `AutoHotkey.chm`; `extra.txt`: always `hh.exe` with `help/extra.chm`, copied by `extraChm` to
  `<temp>/intellij-autohotkey/extra-<crc32>.chm` because `hh.exe` cannot read from the JAR; the CHM is built from
  `help/extra.hhp`) and shows the chooser for several entries. `hh.exe` remembers the window size per CHM file, so a
  new copy (new plugin version) is unknown to it; the window `main` in `[WINDOWS]` of `extra.hhp` (default window)
  gives it a usable start size in physical pixels instead of the small default in the top right corner.
- `AhkHelpElement` is the target of a link inside a page.
- `AhkManual` + `AhkManualAction` (menu *Help > AutoHotkey Plugin Manual*, also a link on the settings page) open
  the user manual (`help/extra/index.htm`): with `help/extra.chm` in `hh.exe` (`AhkExternalHelp.openExtra`), otherwise
  the files listed in the `[FILES]` section of `help/extra.hhp` are copied to `<temp>/intellij-autohotkey/manual/` and the
  start page opens in the browser. `extra.hhp` is the single list of the manual's files (pages and `help/styles/`);
  `testManualFilesAndLinks` checks that every page is listed and every link and anchor between them exists.
- Sidebar and toolbar of the manual (CHM and browser): `help/styles/content.js`, an adapted copy of the script of the
  AutoHotkey help (changes listed in its head), replaces the navigation pane of `hh.exe` (window `main` in
  `extra.hhp` without navigation pane and toolbar). Every page loads it in `<head>` and starts it with
  `<body><script>site.init();</script>`; the page then builds the layout and shows itself in a frame. Its data in
  `help/styles/source/` are generated from `extra.hhc` (Content), `extra.hhk` (Index) and the pages (Search, one entry
  per page and per `<h2>` with an id); a private build script writes them and then runs `hhc.exe`.
  `testManualSidebarData` checks that they are up to date. Color scheme and font size are not saved: writing a
  file needs ActiveX, and `hh.exe` asks for every page whether to allow it; `extra_chm_config.js` next to the copy of
  the CHM file is only read. `dark.css` is not used by the popup.
- `AhkHelpAction` (menu *Help > AutoHotkey v2.0 Help*) and `AhkHelpAction.V21` (*AutoHotkey v2.1 Help*) call
  `AhkExternalHelp.openDocs(project, level)`: the command line of the settings with the key `/docs/index.htm`,
  otherwise `hh.exe` with `findChm()` / `findChmV21()`, otherwise `AhkBundledDocs` copies the help shipped with the
  plugin (`help/docs/` or `help/v2.1/docs/`, listed from the plugin JAR) to `<temp>/intellij-autohotkey/docs-<version>/`
  (reused while the JAR is unchanged, stamp file `.stamp`) and opens `index.htm` in the browser.
- In a compiler directive `;@Ahk2Exe-...` the help key is `@Ahk2Exe` (`AhkDocumentationProvider.pragmaKey`), an
  entry of `docs.txt` that points to `/docs/misc/Ahk2ExeDirectives.htm`.
- Doc comments: `AhkDocComment.of(definition)` finds the `/** */` before a function, method, class, property or
  field (the statement of the field; pragma lines `;@...` in between are skipped; the lexer splits a block
  comment into several `BLOCK_COMMENT` tokens; they are joined) and parses description and
  tags, with absolute ranges of `@param` names and types for warnings; cached until the next PSI change.
  `AhkOwnDoc` renders the page (`DocumentationMarkup`, Markdown via the platform's `DocMarkdownToHtmlConverter`,
  signature from `AhkCommandInfo.ownSignature`), finds the definitions of the token under the caret through the
  `AhkDefinitionReference` (`definitions`; after the dot of an expression with a declared type only the members
  of its own classes, `receiverClasses`, for a class object only static members and nested classes,
  `isClassMember`, and of several only those of the nearest class of the chain, `nearest`; own definitions go before
  the help topics in
  `AhkDocumentationProvider.generateDoc`), for properties and fields the kind and the declared type
  (`memberType` via `AhkTypeDeclarations.memberType`, at a use from the type left of the dot; `shortInfo` for
  Ctrl+hover), builds the overview for several matches and the links
  `psi_element://ahkdef:<offset>:<url>` (`link`/`resolveLink`) and resolves `@see` targets. Completion items of
  own functions, methods and classes carry the definition as lookup object
  (`getDocumentationElementForLookupItem`); `AhkCommandInfo.Parameter.description` feeds the parameter info.
  `AhkTypeDeclarations.lookup(PsiElement, name)` adds the types of `@param {Type}` of the enclosing function to the
  pragmas. `annotation/AhkDocCommentAnnotator` warns about unknown parameters and classes (on the file, because the
  ranges lie outside of the definitions); `inspection/AhkDeprecatedInspection` (local inspection, also in Inspect Code)
  strikes out uses of deprecated definitions, including properties and fields (`AhkDocComment.of` takes an
  `AhkClassProperty` or an `AhkFieldTarget`, whose comment stands before its statement), and the marker of the
  deprecated pragma `;@declare-auto-type` (`AhkTypeDeclarations.deprecatedMarkerRange`). The tag lists are in
  `AhkDocComment` (`TAGS` with a meaning, `TOLERATED_TAGS` such as `@author`: `others()`, own sections in
  `AhkOwnDoc` and own blocks in `AhkDocCommentFormatter`); any other tag is text of the description and an entry of
  `unknownTags()`, reported by `inspection/AhkUnknownDocTagInspection` with a quick fix to the most similar tag
  (`EditDistance.optimalAlignment`, at most 2). `completion/AhkDocTagCompletion` completes the tags after `@` and the
  undescribed parameters after `@param ` (`AhkTypedHandler` opens the popup after `@`); `template/AhkDocEnterHandler`
  (`enterHandlerDelegate`) writes the skeleton after `/**` + Enter.

The help under `src/main/resources/help/` is part of the repository: `docs/` is a copy of the AutoHotkey
documentation (currently v2.0.31) and can be replaced by a newer one at any time, `v2.1/docs/` the same for
AutoHotkey v2.1 (currently v2.1-alpha.39), `styles/` holds the stylesheets
the plugin uses (copied from `docs/static/`), `extra/` the plugin's own pages (manual, pragmas, images),
`lookup/` the lookup files, and `extra.hhp`/`.hhc`/`.hhk` the HTML Help project for `extra.chm` (compiled
with `hhc.exe extra.hhp`; the compiled `extra.chm` is checked in as well).

## Formatter (`formatter/`)

- `AhkFormattingModelBuilder` creates the block tree and the spacing rules from the code style options. Spacing
  rules never change line breaks.
- `AhkFormattingModel` (a `PsiBasedFormattingModel`) handles formatting through the PSI
  (`CodeStyleManager.reformat(PsiElement)`: previews of the code style page, refactorings). A line break is a real
  token (`CRLF`, one token per run of line breaks) but no formatter block, so the whitespace between two blocks can
  contain `CRLF` tokens. `replaceWithPsiInLeaf` splits the new whitespace like the lexer (runs of line breaks and of
  other whitespace) and puts it into the existing `CRLF` and whitespace tokens (reusing, adding, removing), so the
  tree equals a fresh parse. The platform's own replacement only knew `WHITE_SPACE` tokens and doubled the line
  breaks. "Reformat Code" works on the document and does not use this. The platform does not reduce surplus blank
  lines through the PSI (only "Reformat Code" does). `assertFormatted` in the tests checks both paths.
- `AhkBlock` computes indents (content of brackets, bodies without a block, `case` bodies, continuation lines)
  and the indent after Enter (`getChildAttributes`, `isIncomplete`). A line comment on a line of its own inside a
  continued statement gets read-only spacing (`isCommentLineInContinuation`: the line break before it is whitespace,
  not a `CRLF` token); the lexer keeps its indentation as its own whitespace token (`IN_SKIP_LINES`,
  `IN_HS_SECTION`), otherwise every reformat would add the indent once more.
- `AhkLanguageCodeStyleSettingsProvider` selects the standard options and the preview, `AhkCodeStyleSettings`
  holds the own options, `AhkCodeStyleSettingsProvider` builds the page and adds the tab *Case*
  (`AhkCaseCodeStylePanel`).
- Case adjustment runs after the formatter in `AhkCasePostFormatProcessor`: it replaces leaf texts whose role
  (from `AhkAnnotator`) has a known spelling (`AhkNames`, `AhkKeywordCase` with `names/keyword-case.txt`,
  modes in `AhkCaseMode`).
- `AhkDocCommentPostFormatProcessor` (always on) aligns the lines of doc comments that start with `*` under the
  `/**` line, which the formatter moves as one leaf; it replaces the text tokens of the comment inside
  `PostprocessReformattingAspect.disablePostprocessFormattingInside` (otherwise the platform shifts the lines of a
  replaced multi-line token once more). The lexer keeps the indentation before `/*` as its own whitespace token.
  With the main switch `DOC_FORMAT` (tab *Doc Comments*, `AhkDocCommentCodeStylePanel`, switches `DOC_*` in
  `AhkCodeStyleSettings`, read and written by name) it rewrites the whole comment with `AhkDocCommentFormatter`
  (a pure text function: parse into description and tag blocks, adjust `@param`, render with alignment, blank lines
  and Markdown-aware wrapping) and replaces its tokens by one; the parameters come from
  `AhkDocComment.documentedDefinition`. Hard breaks (two spaces, backslash, `<br>` at the end of a line) split the
  text into segments that are wrapped one by one, in the description and in tag texts; with wrapping,
  `AhkDocCommentFormatter.splitAtBreaks` also splits after a `<br>` inside a line (outside code spans). In
  *Ctrl+Q* only `<br>` is a line break: two spaces and a backslash at the end of a line are for the source only
  (the platform's converter ignores two spaces; `AhkOwnDoc.withoutSourceBreaks` removes the backslash, not in code
  blocks), and `<br />` of the converter or the author becomes `<br>`.
- `AhkParagraphFillHandler` (*Edit > Fill Paragraph*) finds the comment in the line of the caret and replaces the
  paragraph by the result of `AhkParagraphFiller` (a pure text function; in doc comments it uses `splitAtBreaks` and
  ends a paragraph at a `<br>` at the end of a line). The platform's own handler does not work here, because line
  breaks are tokens. The right margin is the one of the language (tab *Wrapping and Braces*, only `RIGHT_MARGIN`).
- `AhkCommenter` defines the comment characters.

`plugin.xml` sets `require-restart="true"`: after a dynamic update of the plugin, the IDE saved the code style scheme
without the AutoHotkey options (`AhkCodeStyleSettings`) when it was closed.

## Spell checking (`spellchecker/`)

Registered in `META-INF/ahk-spellchecker.xml`, an optional dependency on `com.intellij.modules.spellchecker`.
`AhkSpellcheckingStrategy` (`spellchecker.support`) passes comments (not `;@` pragma comments), strings without
quotes and escape sequences, and `HOTSTRING_TEXT` to the spell checker; names in the code are not checked (a
"change to" fix would change one occurrence only; names are changed with Rename). `AhkDictionaryProvider`
(`spellchecker.dictionary.runtimeDictionaryProvider`) supplies the dictionary *AutoHotkey*: all names of the name
lists and their parts. The inspection itself belongs to the bundled Grazie plugin, which the tests don't load; they
check the tokenizers and the dictionary directly.

## Structure (`structure/`)

`AhkStructureViewFactory` → `AhkStructureViewModel` → `AhkStructureViewElement` (hotkeys/hotstrings, classes,
functions, properties, labels; skips blocks; the fields of a class as `AhkFieldTarget` nodes from
`AhkDefinitions.fields`, typed ones with their type as location string), sorted by `AhkStructureSorter` (fields in
the order of the code, the layout of a struct). `AhkBreadcrumbsProvider` provides breadcrumbs
and, through the platform, sticky lines. `AhkFoldingBuilder` (`lang.foldingBuilder`, dumb-aware, syntax tree
only) folds brace pairs, block comments (the lexer returns them in several `BLOCK_COMMENT` tokens), continuation
sections, runs of comment and `#Include` lines and `;region`/`;endregion` and `;{`/`;}` regions. The platform's
custom folding providers only know `//`, `#` and `/*` as comment prefixes, so the regions are recognized here.

## Run and settings (`run/`, `settings/`)

- `AhkSettings` is an application-level light service (`@Service`, stored in `autohotkey.xml`): AutoHotkey path,
  external help command, trigger of the automatic validation, Ahk2Exe path and compression, language level of
  files without `#Requires` (`LANGUAGE_LEVEL_TRACKER` for cached levels), automatic detection
  of the installation, the launcher and Ahk2Exe (`detectAhk2Exe`). `findAutoHotkey(script)` replaces the launcher
  by the v2 interpreter next to it (`v2Interpreter`) if the script requires AutoHotkey 2.0
  (`AhkVersion.scriptRequirement`, read from the saved file with `AhkCompiler.readDirectives`); used by running and
  validating. `scriptTarget(script)` gives the language level of the saved script (`#Requires`, otherwise the
  default level) and the bitness; for level v2.1 `findAutoHotkey(script)` and `findInterpreter(script)` return the
  v2.1 interpreter (`findAutoHotkeyV21`: configured path `autoHotkeyV21Path`, otherwise the newest version folder
  `v2.1...` of the installation or entry of `UX\installed-files.csv`, `detectAutoHotkeyV21Dir`, compared with
  `AhkVersion.compareVersions`), never the launcher; `notFoundMessage(script)` names the missing program.
- `AhkSettingsConfigurable` is the settings page; changing the path updates the library roots, changing the
  language level parses the open files again. `AhkTextRenderer` shows the texts of combo boxes and popup lists (the
  factory methods `SimpleListCellRenderer.create` are scheduled for removal).
- `AhkRunConfigurationType` (with its factory), `AhkRunConfiguration`, `AhkRunConfigurationOptions` and
  `AhkRunConfigurationEditor` form the run configuration; `AhkRunConfigurationProducer` creates it from the
  context; `AhkRunState` builds the command line and starts the process; `AhkErrorFilter` links load errors in
  the console.

## Validation with AutoHotkey (`validate/`)

- `AhkValidator.target` picks the script: the one of the selected `AhkRunConfiguration` (`RunManager`) from any
  file (one tool = one project), otherwise the file itself. `AhkValidator` saves all modified documents (`saveAllDocuments`: each one left unsaved is saved once more on its own; each one that was unsaved before and whose file on disk still differs, because the platform dropped it without writing, is written by `writeStale`; otherwise the action stops with an error and a log entry), writes a copy next to the script
  (`copyPath`) with `#Warn All, StdOut` appended (`withWarnToStdOut`, keeps encoding and line separator) and runs
  `AutoHotkey [launcher.ahk] /ErrorStdOut /validate copy` (command line from `AhkRunState.createCommandLine`) as a
  background task with a timeout (in case a dialog blocks it). `restorePaths` maps the copy back to the original
  in the output. It parses the first `path (line) : ==> message` that is not a warning, stores the result (also
  "accepted" for the file the validation was started from, if the script includes it, directly or indirectly)
  and shows the output in a console with `AhkErrorFilter` (manual runs always, automatic runs only on an error).
- `AhkValidation` (project light service) keeps the result per file together with the document's modification
  stamp; a result is ignored as soon as the document changes. `AhkValidationAnnotator` marks the error line,
  `AhkSyntaxErrorAnnotator` adds "(AutoHotkey accepts this code)" to the parser's syntax errors.
- `AhkTargetPresentation` sets the menu text of the actions that use `AhkValidator.target` (Validate, Compile)
  in their `update`: bundle key `action.<id>.target` with the name of the run configuration or file (shortened to 40
  characters, no mnemonic), description with the script relative to its content root (`path`). The project actions
  (Deploy, Set Version, Create Settings) name the project (`AhkProjectRoot.update`).
  `AhkValidator.includes` caches the files included by the main script (`CachedValuesManager`, PSI and VFS
  structure changes) for the result of an included file.
- `AhkValidateAction` is the menu action; `AhkValidateTriggers` (application listener for
  `FileDocumentManagerListener` and `AnActionListener`) starts the validation after saving or after
  *Reformat Code*, according to `AhkSettings.ValidateTrigger`.

## Compilation with Ahk2Exe (`compile/`)

- `AhkCompileAction` is the menu action; `AhkCompiler.compile` uses the same target as the validation
  (`AhkValidator.target`), saves all modified documents (`AhkValidator.saveAllDocuments`) and requires a line
  `;@Ahk2Exe-Base` in the script (`hasBaseDirective`); otherwise a balloon notification (group `AutoHotkey`)
  offers "Add Ahk2Exe directives"; without Ahk2Exe it shows a hint in the editor (a dialog without an editor).
- `AhkAhk2ExeHeader` builds the head of compiler directives as live template (placeholders for name, version
  in `;@Ahk2Exe-SetVersion`, description, copyright; values without quotes, aligned in one column; base
  `AutoHotkey32/64.exe` after `#Requires`) and inserts it below the first `#Requires`
  line; used by the notification and by the intention `AhkAddAhk2ExeHeaderIntention` (Alt+Enter in files without
  base directive, no warning; `startInWriteAction` is true, otherwise the platform keeps the document read-only
  while the intention runs; description under `intentionDescriptions/`).
- It runs `Ahk2Exe /in script /compress n /silent verbose` (`createCommandLine`, working directory = folder of the
  script, ANSI code page) as a cancellable background task with a timeout and shows stdout/stderr plus a summary in
  a console with `AhkErrorFilter` (syntax errors have the `/ErrorStdOut` format). `compiledFile` reads the path of
  the executable from the output ("Successfully compiled as: ..."); the plugin refreshes it in the VFS.
- Run configuration option "compile first" (`AhkRunConfiguration.isCompileFirst`, `ExeConsole`): `AhkRunState`
  overrides `execute`. It runs `AhkCompiler.run` (modal progress on the EDT) and, if that fails, returns a console
  with the Ahk2Exe output and a `NopProcessHandler` that terminates at once. Otherwise it starts the executable
  (`exeCommandLine`): `TERMINAL` = `PtyCommandLine` + `KillableProcessHandler` (`setHasPty`) +
  `TerminalExecutionConsole` (the Ahk2Exe output is printed first, with CR LF); `WINDOW` = `powershell.exe
  -EncodedCommand` with `Start-Process -Wait -PassThru; exit $p.ExitCode` (`startProcessScript`), because
  `cmd /c start /wait` does not return the exit code. `checkConfiguration` requires `;@Ahk2Exe-Base` and Ahk2Exe
  instead of the AutoHotkey program.

## Installer and versions (`install/`)

- One tool = one project: `AhkProjectRoot` is the project root (`ProjectUtil.guessProjectDir`, local only), its
  `settings.ahk-v2-plugin.ini` and `update` for the presentation of the three project actions (visible in every
  project with a local root, also without AutoHotkey files, since they work for tools in any language; plugin logo;
  text with the project name, description with the root). `containsAhkFiles` (`FileTypeIndex`) tells the template
  whether the project is an AutoHotkey tool.
- `AhkDeployAction` ("Deploy to Local Target...", Code menu, context menus) calls `AhkDeployer.deploy`: the INI in
  the project root (missing: offers `AhkSettingsFile.create`), `prepare` in a background task (reads the INI, finds
  the scripts to compile, plans, asks Git for uncommitted changes), `AhkDeployDialog` (always; prominent notice for
  `RequiresAdmin`, `Message`, overview = compile steps and the copy sections without comments, warnings, link
  "More..." to `/extra/installer.htm#Uncommitted`), then `execute` in a background task: compile each script of
  `Prepared.compile` (`AhkCompiler.run`, then the plan is created again because the executables exist now), move
  the confirmed files of `[Cleanup]` to the Recycle Bin, copy; then (also after a failure)
  `AhkDeployer.refreshFiles` brings targets and removed files into the VFS at once (the copier writes with plain
  file IO; without it a new copy has no `VirtualFile` until the file watcher reports it, and navigation to
  `#Include <Name>` fails), and `AhkLibraryRootsProvider.changeRoots` reports a Lib folder the deployment created;
  report in a console of the Run tool window. Problems before the start are collected and shown together; nothing
  happens then. No commit, no tag.
- Compile before copying (`Compile`, default true): each copy source that names an `.exe` without wildcards
  (`AhkDeployPlan.executable`) and has a script of the same name next to it (`AhkDeployer.scriptOf`) is compiled
  from it, each script once; it needs `;@Ahk2Exe-Base`, and `compiledExe` must be that executable. With
  `Compile=no` only the warning "executable older than the scripts next to it" (`newerSources`).
- `AhkDeployConfig` reads `settings.ahk-v2-plugin.ini` (sections `[Deploy]`, `[Install]`, `[InstallIfMissing]`,
  `[Cleanup]` (`CleanupEntry`, the only section where a key may repeat), `[AddBanner]`, `[SetVersion]`; the target
  `{set target}` (`TARGET_PLACEHOLDER`) is an error; the last two as `AhkFileRules.Rule`s: `AhkPathPattern` = selector
  like a line of `.gitignore`, value yes/no with an optional `Style`, the last matching rule wins; keys
  case-insensitive, `;` comments only at the line start, one pair of quotes removed from keys and values, duplicates,
  unknown sections and unknown keys are errors). Mistakes have a scope: those of the file
  itself stop every action, the others only Deploy (`errors`) or Set Version (`versionErrors`); `warnings` for the
  confirmation. Until 3.0.0, the settings file of version 2.1 (`AhkDeployConfig.LEGACY_FILE_NAME`,
  `settings.ahk-plugin.ini`) is still read: the file name tells the format, `AhkDeployConfig.file` finds the new
  file first, then the old one (`isLegacy`, `load`, `parse(text, legacy)`; with both, `prepare` warns about the
  old one). `AhkSettingsFormat` knows the old names (`[Install]` for the options, `[Overwrite]`, `[KeepExisting]`,
  `[ApplyCopyNotice]`, `CopyNotice`, `CompileBeforeInstall`): `current`/`currentKey` map them for
  `AhkDeployConfig` and `AhkSettingsEdit.rename`, `written` gives `withLine` the old section name, `newSection`
  and `isOldOption` let the new file name the new name (`install.ini.section.old`, `install.ini.key.old`,
  `install.ini.install.option`), `updated` renames headers, option keys and the names in comments.
  "Update Settings" in `AhkDeployDialog`, or in the error dialog of an old file with errors (`deploy.errors.legacy`)
  → `AhkDeployer.updateSettings` writes the new file and removes the old one (a rename for Git), then the deployment
  starts again. Library projects (`AhkLibraryProjects.collect`) count
  folders with either file.
  `AhkDeployPlan` resolves `Destination`, variables (`variables()`: `include/AhkFolderVariables` =
  the folder variables of AutoHotkey via `SHGetKnownFolderPath`, shared with `#Include`, plus `LIBRARY_PROJECTS`; no
  environment variables), `%DESTINATION%`, `%%`, `` `n `` in `Message`, sources (relative to the project root, no
  `..`, wildcards only in the file name; `willExist` = the executables that the compilation creates) and targets
  (folder rules, a target given twice is an error) into `Step`s.
- `[Cleanup]`: `AhkDeployPlan.addCleanup` resolves the folder like a target and the selector like a source relative
  to it into `Removal`s (each file once; a folder value that is a file, and a file matching a target of a `Step`,
  are errors). After `AhkDeployDialog`, `AhkCleanupDialog` (only with removals; every absolute path grouped by
  line; "Remove and Deploy", "Deploy Without Removing", "Cancel" as default button) decides whether `execute` removes
  them. `AhkDeployCopier.recycle` moves them in the IDE process with JNA (`FileUtils.moveToTrash`), only on a fixed
  drive (`Kernel32.GetDriveType`; other drives have no Recycle Bin, and the shell would delete for good); with
  `RequiresAdmin` the elevated script removes them first
  (`Microsoft.VisualBasic.FileIO.FileSystem.DeleteFile … SendToRecycleBin`, `DriveInfo.DriveType`, log lines
  `REMOVED`/`NOTREMOVED`, `readRemovals`). A failed removal stops the deployment before copying.
- Banner: `AhkBanner.text` reads `Banner` (value, `@library`/`@standard`, `file:`, `find:` = plain file
  name searched upwards from the project root by `AhkBanner.find`, the nearest wins), `AhkDeployPlan.banner`
  decides per source (only `[Install]`, an including rule for `[InstallIfMissing]` is a warning; AutoHotkey files
  implicitly, others by rule; binary files never, silently; style of the rule or `AhkFileRules.builtinStyle`) and
  records what `AhkDeployPlan.summarizeBanner` needs after all steps: with `Banner` and no banner written a
  hint (`AhkDeployPlan.hints`, gray in `AhkDeployDialog` via `Prepared.hints`) for capable files not excluded by `no`, or
  if there are only other files that are not binary; without `Banner` a warning for the first file of an including rule
  and one for raw AutoHotkey files; nothing after a mistake of the banner) and `AhkBanner.lines` renders the comment (line or block style, placeholders of
  `AhkBanner.Values`, a line whose placeholders are all empty is left out; `{version}` from
  `AhkVersionDirective.findIn`, `{commit}` from `AhkDeployPlan.gitCommit` (Git only if the text uses it; HEAD once
  per plan, `git status --porcelain --ignored` per source), `{include}` from `AhkDeployPlan.include` (target
  relative to `AhkDeployPlan.libraries`)). The templates `AhkBanner.LIBRARY`/`STANDARD` are fixed lists laid out
  like `AhkAhk2ExeHeader` (same lines from Project to Deployed, `LIBRARY` with Use). `AhkDeployPlan.targets` resolves without Git, for callers that only need targets
  (`AhkLibraryProjects.scan`, `AhkAddToLibraryProject`). `AhkBanner.apply` puts it in front of the bytes
  of the source, after a first line `<?xml`/`#!`/registry header/`@echo off` (`hasHeaderLine`; Set Version moves a version line right before it behind it, `AhkSetVersion.moveBehindHeader`; encoding from the byte order mark, otherwise ASCII with `_`; line
  ending of the first line), and leaves out `Step.dropLine` (the version line of a file whose banner uses
  `{version}`; a script keeps it with `;@Ahk2Exe-Base` or without a fixed version); `AhkDeployCopier.copyFile` writes
  the result, the elevated copy gets it as a prepared file in the temp folder.
- Origin (`EmbedOrigin`): `AhkDeployPlan.origin` gives the `Step` of an executable of `[Install]` with a script of the
  same name the text of `AhkExeOrigin.block`; `AhkDeployCopier.copyFile` appends it to the copy
  (`AhkExeOrigin.append`), the elevated copy gets a prepared file. `AhkExeOrigin.certificateTableSize` reads the PE
  headers: a signed executable and a file that is no executable stay unchanged (checked again when copying, because
  the executable may have been compiled after planning). `AhkBanner.builtin` takes folder and computer out of the
  built-in templates. The computer name is the variable `A_ComputerName`.
- Read-only attribute: `AhkDeployCopier.copy` (and the elevated script, via `FileInfo.IsReadOnly`) removes it from an
  existing target of `[Install]` before writing (`clearReadOnly`; a failure is a failed step) and sets it after the
  modification time (`setReadOnlyQuietly`; a failure is ignored, e.g. on network drives). `[InstallIfMissing]` never
  touches it. `recycle` and the elevated removal remove it before moving to the Recycle Bin, and
  `AhkAddToLibraryProject` removes it from the new project file (`Files.copy` keeps the attribute of the library
  copy).
- Library projects: `AhkLibraryLayout` = the two modes (setting `libraryProjectsFolder` empty or not), the user
  library folder, library names (`parseName`) and the naming rule (`<Lib>\v2\Gui.ahk` ↔ `<projects>\Gui`: new projects lie
  directly in that folder, the subfolders of the name are only the deploy target).
  `AhkLibraryProjects` finds the projects in that folder recursively (a folder with an INI, not below it, not in
  `.` folders, at most 8 levels) and maps each target of their plans (outside the project) to `Source` (project,
  source; the project of the naming rule wins; the line shift = lines of the copy minus lines of the source), kept
  for 5 seconds; `refreshAll` after a change of the setting and after each deployment.
  `AhkLibraryCopyAccess` (`writingAccessProvider`) makes those copies read-only, `AhkLibraryCopyNotification`
  (`editorNotificationProvider`) shows the notification bar (above a library file without project the notification bar with the link
  to `FromFile.create`; in Lib-direct mode above a `.ahk` file of the user library folder a hint with the links to
  the settings page and "Don't Show Again", stored in `PropertiesComponent`), `AhkOpenLibraryProjectAction` (group `AutoHotkey.CodeActions`,
  only visible on a copy) opens the project (`ProjectUtil.findAndFocusExistingProjectForPath`, otherwise
  `openOrImport` in a new frame) and the source at the caret line minus the banner lines. `AhkLibraryActions`:
  `NewFile` (File > New, file from the template "AutoHotkey Script" in the Lib folder; in Lib-src mode
  `AhkLibraryNameDialog` warns and its main button creates a project), `NewProject` (File > New and
  `WelcomeScreen.QuickStart`, only in Lib-src mode), `FromFile` (group `AutoHotkey.CodeActions`, a library file
  without project); `AhkNewLibraryProject.create` writes folder, source and the INI from
  `install/settings-library.ahk-v2-plugin.ini` (never into an existing folder; `Destination` always the user library
  folder itself, the folders of the name in the target (`$install$`), for a version folder (`AhkVersionedName`: `v` and
  numbers) `Gui-v2.ahk=v2\Gui.ahk` and the matching `#Requires` in a new source, so that targets in other
  library folders need no change of `Destination`; the user settings are merged in, `AhkSettingsFile.created`), then the project is opened.
  `AddToProject` (same places and a second link in the notification bar) lists `AhkLibraryProjects.projects` in a
  `JBPopupFactory` chooser (`AhkAddToLibraryProject.sorted`: projects of the subfolder of the file first);
  `AhkAddToLibraryProject.add` copies the bytes into the project root (from a version folder always with the version in
  the name, `x-v2.ahk`; `freeName`: `x_added.ahk`,
  `x_added [1].ahk` … with the target `{set target}` if the name is taken) and appends the line to `[Install]`
  (`AhkSettingsEdit.withLine`; the target is the folder of the library file relative to the resolved `Destination`,
  otherwise absolute with `%A_MyDocuments%`). `AhkSettingsEdit.read`/`Stored.write` keep the encoding and byte
  order mark of the INI.
- `AhkSettingsRenameListener` (`refactoring.elementListenerProvider`): for a file or folder under the project root
  with an INI it remembers the old relative path; after the rename or move (`invokeLater`, outside the refactoring)
  `AhkSettingsEdit.rename` computes the new text (pure text function, one call per `TargetMode`): the keys that
  name the path (sources of the copy sections exactly or below a renamed folder; for a renamed `.ahk` also the
  source `<name>.exe` next to it; selectors only without wildcards, anchored unless the path is in the root). If the
  file name changes and a copy line has a folder target (decided like the deployment,
  `AhkDeployPlan.isFolderTarget` with `Destination` and variables) or a target with the old name, the result has
  `choice`: a four-button dialog offers `KEEP_NAME` (folder target + old name), `RENAME` (old-name target gets the
  new name; `[Cleanup]` lines for the old targets of `[Install]`), `SOURCE_ONLY` ("Edit Myself", opens the INI at
  the target) and Cancel. Without choice the `SOURCE_ONLY` text is written and an information dialog ("OK"/"Edit
  Myself") shows it. In every mode a `[Cleanup]` line without wildcards that names a new target exactly (textual
  comparison) is removed. The document is changed in one write command (only the differing middle part) and saved.
  A differing `;@Ahk2Exe-ExeName` of the renamed script (`AhkDeployer.compiledExe`) adds a note at the start of the text (long texts scroll). The platform's
  rename preview cannot be extended for file renames from the Project view, hence the dialogs.
- `AhkCreateSettingsAction` ("Create Settings...", only while the root has no INI) and the missing-file question of
  Deploy call `AhkSettingsFile.create`: the resource `install/settings.ahk-v2-plugin.ini` (one line per option, no
  explanations; `$install$` = `mainLine`, the script `<folder>.ahk` or its .exe) gets the user settings (`created`) and
  is completed (`complete`: explanations unless `AhkSettings.isExplainNewSettings` is off, CR LF), written into the
  project root in a write command and opened; an existing file is only opened, never overwritten. If
  `AhkLibraryProjects.isBelow` (below the library projects folder, not inside another library project), the text is
  `AhkNewLibraryProject.existing` instead: the template of library projects with every AutoHotkey file of the root and
  the target `{set target}` in `$install$` (`AhkVersionedName.target` if the name has a version).
- `AhkUserSettings` merges the user file (`AhkSettings.getUserSettingsName`, found by `AhkBanner.find`) into a settings
  file, for new files and for the link "Apply User Settings": a pure text function (`merge`) with the precedence
  project, user, system. A system value is a line equal to that of the template. Each user line is checked by parsing it
  alone with `AhkDeployConfig`; a second run changes nothing. `notify` reports the result (new files: only warnings; for
  a new library project in its own window), including the project lines kept against a different user line.
- `AhkSettingsCompletion` completes the INI: a `CompletionContributor` for any language that checks the file name, so
  it does not depend on a plugin for INI files. `suggest` decides from the text, the caret and the file system
  (variables from `AhkDeployPlan.variables`, names from `AhkFolderVariables.NAMES`; no network paths, they may hang). In
  our lines it stops all other contributors (also while typing, otherwise the IDE offers the words of the file).
  `Typing` opens the popup after `=`, `%`, `\` and `/`; `Filter` keeps typed characters from inserting a suggestion.
- Explanations of the INI: `AhkSettingsHelp` reads `install/settings-help.html` (one topic per option, section and file
  header), as HTML for the popup and as wrapped `;; ` lines for the file; the examples (`<pre>`) only appear in the
  popup. `AhkSettingsExplain.compact` and `restore` work on the text alone: lines of the user never change and never
  move. `restore` adds the missing lines of the template commented out; `generic` is the only place that decides which lines these are (all but `$install$`). In `[Deploy]` comments of the user form a group with the
  option below. `AhkSettingsNotification` is the bar (a link that changes nothing is left out; checked again after
  edits), `AhkSettingsDocumentation` the quick documentation: a `DocumentationTargetProvider` by file name, so it does
  not depend on a plugin for INI files; it only answers at a caret, so that the mouse shows no popup. Its nested `Links` opens the link to the manual in `extra.chm` and returns the
  same target, because the platform would hand an unresolved link to the browser.
- `AhkSetVersionAction` ("Set Version...") calls `AhkSetVersion.run`: in the background the files of the project content
  under the root (`projectScripts`, `ProjectFileIndex`) are filtered (`candidates`: AutoHotkey files not excluded, other
  files included by `[SetVersion]`) and read, and `prepare` collects their version lines (`Script` with `Style`;
  `added()` = no line yet (any candidate without a line), it is added by `insertionOffset`/`versionLine`; several lines
  or a computed value are errors; binary files a warning; different versions are listed; `current` = the highest by
  `AhkVersionDirective.compare`), the Git state (`status`: untracked files prevent the commit, changed versioned files
  are listed) and the tags `v*`; `AhkSetVersionDialog` (patch/minor/major/other, one check box "Commit the project and
  create tag v…", message of several lines, which Git keeps as it is with `--cleanup=whitespace`; validates the version
  and that the tag is new; `AhkDialogs`, also used by the dialogs of Deploy: short lists, wrapped texts, scrolling
  content, size remembered for all projects), then all values are replaced in one `WriteCommandAction` (undoable) and
  saved, and `commitAndTag` runs in the background (`check-ref-format` first, then commit of the project, annotated
  tag); result as notification. No INI needed; if there is one, `prepare` uses its `versionRules` and stops on
  `versionErrors`. Without any file to change, `Prepared.missing` (`Missing`: no INI, no including line, including lines
  match nothing) gives the hint `missingText`; `offerSettings` offers *Create Settings* (`AhkSettingsFile.create` with
  the section) or opens the INI; both put the caret at `[SetVersion]` (`AhkSettingsFile.open`, `sectionLine`).
  `AhkVersionDirective.findIn` finds `;@Ahk2Exe-SetVersion` and `;@SetVersion` in AutoHotkey files and `<start>
  @SetVersion x [<end>]` in others. The Ahk2Exe head (`compile/AhkAhk2ExeHeader.insert`) takes over an existing version
  line of either kind (removes it, its value is the default of the version placeholder).
- `AhkVersionDirective`: `keyword` = `;@Ahk2Exe-SetVersion` with `;@Ahk2Exe-Base`, otherwise `;@SetVersion` (Ahk2Exe
  also obeys directives of included files, the last version wins); Set Version writes the line with it, `tagged`
  rewrites the copies in `AhkDeployCopier.copyFile` (byte by byte, not for `[InstallIfMissing]`). Finds both as Ahk2Exe
  does (trimmed line, any case, ` ;` comment cut off, block comments and `IgnoreBegin`/`IgnoreEnd` skipped,
  `/*@Ahk2Exe-Keep` counts), `bump`, `isValidVersion`, `compare`, `tagName` (`v<version>`).
- `AhkDeployGit`: `git` on the command line (no Git4Idea) in the project root: `status --porcelain
  --untracked-files=all -- .`, `check-ref-format`, `rev-parse --verify`, `commit -- .` (all versioned files under the
  root, staged changes outside stay staged), annotated tag on HEAD.
- `AhkDeployer.compiledExe` guesses the output file of Ahk2Exe (`;@Ahk2Exe-ExeName`, otherwise `<script>.exe`).

## Encoding (`encoding/`)

- `AhkAnsiNotification` (`editorNotificationProvider`): a local text file (not binary, not `.cmd`/`.bat`, at most
  10 MB) whose charset is UTF-8, without byte order mark, whose bytes are no valid UTF-8 (`isValidUtf8`, strict
  decoder) gets a warning notification bar with "Convert from ANSI to UTF-8": `convert` decodes the bytes with `ansiCharset`
  (`native.encoding`, windows-1252 if that is unknown or UTF-8), replaces the document text in one write command
  (undoable) and saves it as UTF-8. Independent of the AutoHotkey file type.

## Debugger (`debug/`, in progress)

The debugger talks DBGp with the engine built into AutoHotkey v2 (`AutoHotkey64.exe /Debug=127.0.0.1:port`). It
follows the DBGp specification; the observed behavior of the engine is covered by the tests (`DbgpTest`,
`AhkDebugTest`).

- `AhkDebugRunner` (`programRunner`, debug executor, AutoHotkey run configurations) opens a `DbgpServer`, starts the
  v2 or v2.1 interpreter (`AhkSettings.findInterpreter`, never the launcher) with `/ErrorStdOut /Debug=…` and starts the
  session with an `AhkDebugProcess`.
- `AhkDebugProcess` (`XDebugProcess`) is a thin adapter: console with `AhkErrorFilter`, waits in the background for
  the engine to connect (`sessionInitialized`; a process that ends, e.g. by a syntax error, ends the session),
  passes commands and breakpoints to the controller and turns its callbacks into `breakpointReached`,
  `positionReached`, `setBreakpointVerified/Invalid` and console output (`OutputDebug`).
- `AhkDebugController` holds the logic and is tested against a fake engine: start sequence (features,
  `stderr -c 1`, breakpoints, then `run`), breakpoint table (the engine moves breakpoints on lines without code and
  shares ids; `breakpoint_get` gives the real line), hit detection by file and line of the top frame, run to cursor
  with a temporary breakpoint, an epoch per stop so that late answers are refused, and chained value requests
  (`max_depth` 0 for `context_get`, 1 for expanding).
- `AhkLineBreakpointType` allows breakpoints only on lines with code (PSI). `AhkSuspendContext`, `AhkStackFrame`
  (first context directly, other contexts as groups, built-in names in a "Built-in" sub-group), `AhkValue` (lazy
  children page by page with `tooManyChildren`, total for Array/Map from `Length`/`Count` plus the non-entry
  children of page 0 (`<base>`, in v2.1 also inherited properties), otherwise `numchildren`, which v2.1 does not
  send (`DbgpProperty.numChildren` = -1: "more" link without a number); "Set Value"; full value
  of shortened strings; watch expression = `fullname`), `AhkDebuggerEditorsProvider` (AutoHotkey file type).
- Evaluation: `AhkNamePath` checks and normalizes name paths (the only expressions the engine can evaluate),
  `AhkDebuggerEvaluator` (per frame) resolves them with `AhkDebugController.resolve` (context of the first name from
  the frame's local variables, otherwise global) and computes the hover range from the PSI (`pathRange`).
  `AhkValueText` converts typed text for `property_set` (numbers, hex as decimal, `true`/`false`, quoted strings
  with backtick escapes), the editor text of a value and the truth of a value. Breakpoint conditions and log
  expressions that are name paths are evaluated by `AhkDebugProcess` before `breakpointReached` (the platform does
  not evaluate them).

- Comfort: `AhkInlineValues` finds the lines of a variable in the scope of the current line (innermost function,
  or top level outside functions and classes) for `AhkValue.computeInlineDebuggerData`; the *Global* group is
  auto-expanded in a frame without locals. `AhkExceptionBreakpointType` (one default breakpoint, disabled,
  properties caught/uncaught) is sent as `breakpoint_set -t exception`; the controller marks stops with the
  reasons `exception`/`error` and `AhkDebugProcess` continues at a kind that is not selected. *Detach* is a
  toolbar action (`registerAdditionalActions`), "Mark Object" a `XValueMarkerProvider` on the object address.
- Attach: `AhkAttach` finds the main windows of running v2 scripts (JNA `User32`, class `AutoHotkey`) and posts
  `AHK_ATTACH_DEBUGGER` with IP and port; `AhkAttachAction` (Run menu) starts the session with an
  `AhkAttachedProcessHandler` (no process of its own, Stop detaches).

The protocol layer (`debug/dbgp/`, plain Java apart from JDOM and the platform's executor and logger):

- `DbgpServer` listens on 127.0.0.1 with a free port; `accept` waits for the engine and stops early when the
  process has ended (a script with a syntax error never connects).
- `DbgpConnection` owns the socket: a reader thread splits the stream into packets (`DbgpFramer`: `length NUL
  xml NUL`, split and merged reads), parses them (`DbgpPacket`: `Init`, `Response`, `Stream`, `Notify`, `Unknown`)
  and completes the future of the command with the same transaction id. `send` can be called at any time, also
  while `run` waits for the next break. Streams and the end of the session go to a `Listener`; malformed packets
  are logged and skipped. All traffic is logged at TRACE level.
- `DbgpCommand` builds `name -i id -x value … -- base64`; values with whitespace are quoted (backslash and quote
  escaped). `DbgpProperty`, `DbgpStackFrame`, `DbgpBreakpoint` read the elements of responses; `DbgpUris` converts
  between Windows paths and the percent-encoded `file:///C%3A/…` URIs of the engine.

## Templates (`template/`)

`AhkTemplateContextType` defines the live template contexts (whole file, code, comment);
`liveTemplates/AutoHotkey.xml` holds the templates. `AhkCreateFileAction` is *New > AutoHotkey Script* with the
template `fileTemplates/internal/AutoHotkey Script.ahk.ft`.

## Resources

| Path | Content | Maintained |
|------|---------|------------|
| `names/directives.txt`, `variables.txt`, `classes.txt`, `functions.txt`, `methods.txt`, `properties.txt`, `nested-classes.txt`, `keys.txt` | name lists | by hand |
| `names/members.txt` | built-in class, base class, own members | generated from the help (maintainer tool) |
| `names/signatures.txt` | signatures of functions, directives and class calls | by hand (generated once from the help); lines that differ from the help end with `; manual` |
| `names/method-signatures.txt` | signatures of methods | generated from the help (maintainer tool) |
| `names/values.txt` | parameter values | by hand |
| `names/options.txt` | options in option strings (MsgBox, Gui, Gui.Add ...) | by hand |
| `names/keyword-case.txt` | keyword groups and spellings for case adjustment (all language levels) | by hand |
| `names/v2.1/*.txt` | AutoHotkey v2.1: differences of the lists, `signatures.txt` and `values.txt` (see below); `members.txt` and `method-signatures.txt` complete | by hand / generated from the v2.1 help |
| `help/lookup/v2.1/docs.txt` | AutoHotkey v2.1: differences of the help lookup | by hand |
| `messages/AhkBundle.properties` | all visible texts | by hand |
| `colorSchemes/AhkDefault.xml` | default colors | by hand |

The list format is simple: names separated by line breaks, spaces or commas, `;` starts a comment, case does not
matter. A new name in a list needs no code change.

A difference file of v2.1 (`AhkResources`) holds only what is new or different: in a name list a name is added and
`-Name` removes it; in `signatures.txt`, `values.txt`, `options.txt` and the help lookup a line replaces all v2.0
lines with the same key (signature and lookup: the name; values and options: `Name Position` or `@Group`), and
`-Key` removes them. Without a difference file v2.1 uses the v2.0 file.

## Tests

- `AhkParsingTest` (`ParsingTestCase`): parses small inputs and checks the tree and the errors. Every input runs
  in its own thread with a timeout to catch endless loops in the parser.
- `AhkPluginTest` (`BasePlatformTestCase`): the whole plugin - highlighting with `checkHighlighting`, completion,
  parameter info, navigation, formatting, help, run configuration, live templates. Tests for `#Include` use real
  files in a temporary directory.
- `install/AhkDeployTest` (`BasePlatformTestCase`): settings file, plans, copying, `[Cleanup]`, library projects,
  "Add to Library Project", INI changes after renaming, Set Version and Git (with a temporary repository).
- `module/AhkModuleTest` (`BasePlatformTestCase`): v2.1 modules with real files in a temporary content root
  (navigation, module files and `AhkLibPath` via `AhkInclude.environment`, Find Usages, Rename, completion,
  parameter info, highlighting, checks, structure view, folding).

`./gradlew test` regenerates lexer and parser first. Test reports are in `build/test-results/test/*.xml`.

Continuous integration: `.github/workflows/build.yml` (Windows runner) runs `test`, `buildPlugin` and
`verifyPlugin -PverifyRecommendedIdes=true`. Without the property, `verifyPlugin` only checks the target IDE
(`build.gradle.kts`, `pluginVerification`). `buildPlugin` includes `buildSearchableOptions`, which starts a headless
IDE and opens every settings page; bundle texts carry markers there, so code must not compare file values with
`AhkBundle` texts (see `AhkCaseMode`).

Local builds: `./gradlew buildPlugin -Plocal` appends a build stamp to the version (`<version>.yyyyMMdd.HHmm`,
newer than the release, older than the next one) and then runs `localPluginRepository`: it copies the ZIP into
`local-repo/` (outside of `build/`, ignored by Git), removes older ZIPs there and writes `updatePlugins.xml`. Adding
`file:///<project>/local-repo/updatePlugins.xml` under *Settings > Plugins > ⚙ > Manage Plugin Repositories* makes
the IDE offer every local build as a plugin update.

## Pitfalls

Things that have caused bugs before:

- **Grammar-Kit**: a rule with an empty operator (only predicates) must guarantee progress, otherwise the Pratt
  loop never ends. A binary Pratt rule is committed after its operator; ambiguous operators (`*` in `f(args*)`,
  `?` in `f(x?)`) need lookaheads. `recoverWhile` is evaluated after every match, not only after a failure, and
  ends a `( ... )*` loop when the element fails. Rule names must not equal token names. Tokens with the same
  value produce only one constant.
- **Lexer**: for equally long matches the first rule wins, so special lookahead rules for whitespace must come
  before the general whitespace rule.
- **Formatter**: use `relativeToDirectParent=false` for indents; bodies on the same line as their head get no
  own indent. `CodeStyleManager.reformat(PsiElement)` inserts empty lines at `CRLF` tokens (the action
  *Reformat Code* is not affected).
- **Extensions** must not use static initialization; put tables into holder classes.
- **Platform code that must run in the background** (e.g. sticky lines) must not be called on the EDT in tests.
- **Files outside the project** get no annotators unless they belong to a library.
- **Line endings**: the files are mixed CRLF/LF; keep the existing line ending when editing.
