ACE GENERATOR 2.28 - QUICK GUIDE
===============================

The page has two main tabs:
  - Application generator: builds the ACE application (steps 1-5, Review, Templates).
  - Specification generator: writes the next version of the API specification
    Word file (see section 10).

Spec first, code after approval
-------------------------------
1. Specification generator: write the new version and get it approved.
2. Application generator, 2. Samples, "From the approved specification":
   choose the approved Word file and the service (or import the mapping
   sheet CSV). Samples 1 and 4 (client request and response) are filled in;
   after Build draft mapping, the Required = M request fields are ticked as
   mandatory. You give the backend samples 2, 3 and 5 as before.
3. The ESQL test then checks your response mapping against the client
   response from the specification.

What the application generator does
-----------------------------------
Builds an App Connect Enterprise application for a new service from:
  - a template (a copy of one of your working applications), and
  - four sample messages, from which it drafts the field mapping.
It runs only on your PC. It makes no internet or AI calls.


1. Install
----------
Needs Java 11 or later. No other libraries.

  a. Make a folder, for example D:\ace-generator
  b. Save both files in it: AceGenerator.java (the web page is inside it) and
     SpecGenerator.java (the specification generator).
  c. Easiest: also save start-ace-generator.bat there and double-click it.
     It compiles, starts the generator and opens the page.
     Or by hand: open a command prompt in that folder and compile once
     (again after every new version):

       javac -d classes AceGenerator.java SpecGenerator.java

     Then start it:

       java -cp classes AceGenerator

  d. Open http://localhost:8080 in your browser.
     Stop it with Ctrl+C in the command prompt.

The first run creates ace-generator.properties in the same folder. When a
new version adds settings, they are appended to the file automatically.
Open it once and check the names: common procedures (audit, header
validation, error details), constants, the URL table, the S1 root element,
node labels and the port. Restart after changing it.


2. Make your templates (once per flow pattern)
----------------------------------------------
Open the "Templates" tab and enter:
  - Application folder: a working application, e.g. D:\Workspace\Repo\XX_FetchSomething_REST
  - Service name used in that application, e.g. FetchSomething
  - Template name, e.g. SOAP, HTTP or S1

The tool copies the application into templates\<name> and replaces:
  - the application folder name  -> ${APP_NAME}
  - the service name             -> ${SERVICE}
  - the service name in capitals -> ${SERVICE_UPPER}  (queue names)
It skips .git, bin, .bar and .class files.

Then open the template files once and check the replacements look right.
You can edit any template file by hand, for example to set TLS 1.2 on the
SOAP node or to change the LoadExp code. Whatever is in the template is
what every new service gets.

Node labels the tool looks for (change them in the properties file if
yours differ):
  HTTP/SOAP: ReqTransformation, ResTransformation
  S1:        Transform2IsoMsg, Transform2ClientMsg, GenerateBusinessErrorResponse
The ESQL module of these nodes is replaced with generated code. All other
nodes (LoadExp, SetCorrelationId, S1Timeout, CheckStatus, subflows) are
copied as they are, with only the service name changed.


3. Generate a service
---------------------
Tab 1, Service: service name, backend type, provider ID, template, output
  folder. Tick any node to remove, e.g. Masking when there is no card data.
  The node is removed and its input and output are reconnected.
  The application name is the service name + "_REST" (app.suffix).

Tab 2, Samples: paste the four messages, then "Build draft mapping".
  Use dummy values only. Give each field a different value, fill in
  optional fields and put at least 2 items in each repeating list.

Tab 3, Mapping: check each row. Status:
  Matched    found by value
  Ambiguous  same value in several fields: pick the right source
  Check      matched by field name only
  Unmatched  no source found: set as Constant, Function, Expression...
  Standard   fixed rule (MsgType, Field_059)
  Manual     you code it by hand (Field_127_022)
  Edited     changed by you
  For HTTP/SOAP, also check the response status path and success value.

Rules:
  Direct      copy the source (request: left out if missing; response: '' if missing)
  Constant    Detail = the value
  Empty       always ''
  Function    Detail = function name; gives '' if the source is empty
  Expression  Detail = any ESQL expression, e.g. envVar.EsbRefNumber
  If          Detail = condition ;; then value ;; else value
  Lookup      Detail = lookup table name (Lookup tables card on the Mapping tab;
              From * = default; without a default the value passes through)
  Custom      written as a TODO comment inside a CUSTOM block
  Skip        not generated
  Field59     S1 field 59 from the message ID
Backend type and Format (client fields are always text):
  Backend type  type of the field on the backend side: Text, Integer, Decimal,
                Boolean or Date. Filled in automatically from a JSON backend
                sample; XML fields start as Text.
                Request:  client text is converted to that type before sending
                          ('' becomes NULL, so the field is left out)
                Response: the backend value is converted to text
  Format        Date: from > to
                  request  e.g. yyyy-MM-dd > yyyyMMdd
                  response e.g. yyyyMMdd > yyyy-MM-dd
                Decimal in the response: optional output format, e.g. #0.00
  Type conversion is applied to Direct and Constant rows. For Function,
  Expression and If, write any CAST yourself in the Detail.

Put [] after repeating elements on both sides, e.g.
  target CustDtls[].CustomerID   source Detail.Rec[].CUSTNO
Each repeating element becomes a WHILE loop with reference variables.
Any target parent used 3 or more times gets a reference variable.

Mand. (request table): tick a field to generate the standard mandatory check
  (mandatory.code / mandatory.reason in the settings file).

Sample 5 (optional): a backend error response. "Check with error sample" on
  the Mapping tab tells you whether it reaches the error branch and which
  reply code is passed on. For S1 it checks the response code field.

Export mapping (HTML or CSV) on the Mapping tab: a mapping document for
  review, sign-off or testers.

Tab 4, Generate: "Preview ESQL" shows the code without writing files.
  "Generate application" writes everything for the service into ONE folder:

    <output folder>\<Service>\
      <Service>_REST\        the ACE application only: import this folder
      tests\                 samples, one-line request, HOW-TO-TEST.txt
      mapping.json           the mapping used (open it again via Saved mappings
                             after copying it into the mappings folder, or use Save)
      mapping.csv
      custom-not-placed.txt  only when a kept CUSTOM block has no place
      bar\<Service>_REST.bar from Build check

  Nothing is written outside this folder. Regenerating with Overwrite
  replaces the whole service folder (after keeping your CUSTOM blocks).

  Build check (BAR) runs build.command from the settings file, for example
  ibmint package. {SERVICE_DIR} is the service folder. Start the generator
  from the ACE command console so the command is found, and add
  --input-path / --project for your libraries.

Keeping your own code: write hand-made code only between
    -- CUSTOM BEGIN <name>
    -- CUSTOM END <name>
  Every Custom row has one, and each generated module has "after_mapping".
  When you regenerate with Overwrite, changed CUSTOM blocks are copied into
  the new code. A block that no longer has a place is saved in
  <App>-custom-not-placed.txt. Changes made anywhere else are replaced.

Tab 5, Test.

  ESQL test (runs the ESQL itself, on this PC; nothing is deployed or sent)
     Choose which ESQL to run:
       - generated from the current mapping, or
       - the .esql files in the service folder, including your CUSTOM code.
     "Run ESQL test" runs the request module on sample 1 and compares the
     backend request with sample 2, then runs the response module on
     sample 3 (with the Environment left by the request module) and
     compares the client response with sample 4. Sample 5 is run too.
     You see: errors with the module line, exceptions (for example a
     mandatory field or a failed CAST), log points reached, the backend URL.
     Test cases can also be run with the ESQL ("Run all cases with the ESQL").

     Not available outside ACE, so replaced:
       - LoadEnvironmentREST / SetAuditInfo: stand-in sets EsbRefNumber, MQMD
       - createAuditMessageREST: only records the log point
       - setErrorCodeDtlsREST: stand-in fills ErrorInfo (no error table)
       - database URL lookup: returns the test value 'url'
       - other library procedures: skipped (listed in Notes)
       - library functions and constants: give them test values (name =
         value), otherwise they show as [not checked]
     The runner supports the statements the generator writes and the usual
     ESQL used around them. Anything it does not support is reported with
     its line, so you know it was not tested.

  The other ways to test:

  A. Dry run (before deployment, no ACE or MQ needed)
     1. Run dry run: your mapping is applied to sample 1 to build the
        backend request, which is compared with sample 2. The final
        client response is built from sample 3 and compared with sample 4.
        Sample 5 shows which branch an error takes, with the error response.
     2. Optional: send the request to the real backend. Enter the backend
        URL (and SOAPAction for SOAP), then "Send request to backend".
        The request box can be edited first: replace any [not checked]
        values, e.g. a date your library function would produce.
        The final client response is then built from the real reply.
        If the backend can't be reached from this PC, use sample 3.
        S1 backends are reached over MQ, so they always use sample 3.
     Not run in the dry run, shown as [not checked]: your library functions,
     Expression and If rows, Custom code, the URL lookup, logging, the
     error table lookup. Mandatory fields missing in sample 1 are listed.
     Header fields that sample 4 does not show are not reported.

  Test cases: add one case per backend response (success, empty list,
     error, bad data...), each with an optional expected client response
     and optional client request. "Run all cases" runs them all; nothing is
     created or sent. Cases are saved with the mapping.

  B. Compare a real reply (after deployment): paste the reply from the
     output queue; it is compared with sample 4, ignoring test.ignore
     fields (RespRefNo, RespTimestamp by default).

  The dry run checks the mapping, not the generated ESQL running in ACE.
  Do at least one real test on the server before release.
  A backend with a certificate this Java does not trust gives a TLS error:
  its CA certificate must be added to the Java truststore (ask your admin).

Review tab: checks .esql files in a folder, or pasted text, for:
  paths written more than twice without a reference, index access inside
  loops, hard-coded queues and URLs, missing log points (by module name,
  review.reqModules / review.resModules), lowercase sss in timestamps,
  passwords in code, TODOs left. Export as CSV.

Templates and import tab, "Import an existing service": paste an existing
  request and response mapping ESQL to turn it into mapping rows. Repeating
  elements, enquiry criteria, functions and mandatory checks are recognised.
  Check rows marked "Inside an IF" or "Inside a loop".

Then import the folder into the Toolkit (File > Import > Existing Projects
into Workspace), check the Problems view, build the BAR and test.


4. What is not generated
------------------------
Check these by hand. They appear as TODO comments or warnings:
  - S1 structure data (Field_127_022) and other Custom rows
  - masking code (add later; the Masking node comes from the template)
  - a whole application without a template (planned)
  - lists of simple values (e.g. ["A","B"]) and XML attributes
  - mandatory field checks (only if you add them as Custom or If)
  - HTTP headers other than Content-Type: application/json
  - namespace prefixes: they must already be declared in your common
    library; the generated file lists the ones it uses at the top
The shared URL variable keeps the first URL found for the flow. If one
service can call two providers, change that part by hand.


5. Changes compared with the current code
-----------------------------------------
  - RespTimestamp uses .SSS (milliseconds), field name RespTimestamp
  - S1: ESB000800 pass-through is checked before other errors, on ErrorCode
  - S1: ErrorDetails is created after APIResponse
  - S1: Field_039 is read as text; all zeros = success; anything else,
    including a missing value, = business error
  - S1 error response is built in the JSON format, without namespaces or
    the old ConsumerContext/ServiceContext/ProviderContext headers
  - OriginalProviderID is not used


6. Command line (optional)
--------------------------
  java AceGenerator.java preview  mappings\MyService.json
  java AceGenerator.java generate mappings\MyService.json
Both print the result as JSON.


7. Safety
---------
  - The page only accepts connections from this PC (127.0.0.1).
  - Templates, samples and mappings stay in this folder.
  - Do not keep real customer or card data in sample messages.


10. Specification generator
---------------------------
Writes the next version of your API specification (.docx). The existing file
is only read; the new version is a new file next to it (or in the output
folder you choose). Your document is used as the pattern, so its styles,
headers, footers and logos are kept.

1. Document: Browse to the current file, e.g. ..._v2.7.docx, and Open.
   Enter Updated by and the Provider ID (used in the sample messages).
   The new version (2.8) and file name (..._v2.8.docx) are shown; you can
   change the version.
2. Services: one row per service of this version.
   - New: give the change description and the API description.
   - Update: choose an existing service (the list shows the services in the
     document); the API list is not changed for it.
   - Affected section is filled in automatically: an existing service's
     section from the version history; new services get the next numbers
     after the highest one (4.21 -> 4.22, 4.23).
3. Fields: per service, the request and response field tables.
   - Update: the tables are read from the service's section. Edit any cell,
     + inserts a field below, G inserts a group row, x deletes. S.No is
     renumbered. The samples attachment is read from the Word file and the
     renamed, new and deleted fields are applied to it automatically.
   - New: fill the tables from a pasted backend sample (JSON or XML; its
     wrapper element is dropped and the fields go under <Service>Req /
     <Service>Res) or from rows copied from Excel in the order
     Field path | Description | Required | Data type | Size | Remarks.
     Data type defaults to String. A repeating group gets a group row
     "<path> - This group may occur multiple times".
   - Export mapping sheet (CSV): when the spec is approved, save the
     service's fields for the Application generator.
   - The same field twice in a table is refused (JSON cannot have it).
4. Generate: writes the Word file. A copy of each service's samples is also
   saved as a text file next to it. The change summary (fields added,
   renamed, deleted) is shown on screen only.

What changes in the Word file:
  - Version history: one new row (version, date dd-MMM-yyyy, service names
    one per line, reason per service, affected sections, updated by).
  - API list table: one row per new service (next S.No, name, description).
  - New service: a new section after the last service section, copied from
    the last service's layout: heading "API Name: <Service>", the API URL
    with the service name in lower case as the last part, the request and
    response tables, and the samples attachment (sample request, sample
    response, error response), shown as an icon like the others. Content
    after the last service (appendix etc.) is not touched.
  - Updated service: its request and response tables and its samples
    attachment.
  - Word refreshes the table of contents and page numbers when you open the
    file (it may ask "update the fields in this document?": answer Yes).

Sample headers: a new service's samples take their headers from an existing
service's samples attachment (Copy layout from, else any service whose
attachment can be read). Only when none can be read are the "Sample header
templates" used (4. Generate). Fill them once with "Take headers from a real
message": paste a real request and response, the headers are taken as they
are; save. They are kept on your PC in spec-headers.json. Until then the
templates are placeholders and Preview warns about it.

Settings (spec.* in ace-generator.properties): heading prefix (API Name:),
table titles, group row texts, date format, version history and API list
column names, sample labels, defaults for Required and Data type.

Check every generated document in Word before you share it, especially
tables that were copied from the previous service (the generator warns
about them).


11. Search, compare and check (Specification generator)
-------------------------------------------------------
Search: choose a specification (recent files are offered in each file box)
and type part of a service or field name. Results show as you type:
services as cards (click one to see its request and response tables and
samples) and fields in a table with the services that use them. Tick "Also
search descriptions and remarks" to search those too.

Compare and check:
  - Compare two versions: services added, removed and changed, field by
    field, plus the new version history rows. Nothing is changed.
  - Check a document: what the generator can find (version, history, API
    list, each service's tables, section number and attachment) and any
    duplicate fields.

12. Working on fields
---------------------
  - Fill from other services: empty descriptions (and sizes) are filled from
    the same field in other services of the document. Typing a field name
    also fills its description when the description is empty.
  - Tick rows, then set Required, Data type or Size for all of them, or
    delete them. The arrows move a row up or down.

13. Preview, checks and after writing
-------------------------------------
Preview changes shows, without writing anything:
  - checks: fields without description, Required not M/O, Size not a number,
    sample values longer than Size, fields outside the root, samples that
    miss table fields or have extra ones, version already in the history,
    new version not higher than the file's;
  - everything that will change, the change summary and a release note text
    for your ticket or email (never added to the document).
Write the Word file then writes it, opens it again and confirms everything
is there (read-back check), and saves the request messages for testing in
the test-messages folder next to it.

14. Application generator extras
--------------------------------
  - Review > Coverage against the specification: spec request fields that
    no mapping row uses, and spec response fields that no row fills (after
    importing the client samples from the specification).
  - Templates and import > Settings file: download your settings, upload
    them on a colleague's PC (the old file is kept as .bak).
  - Templates and import > Self-test: checks Java, settings, the ESQL test
    engine and Word attachments, and the opened specification.


15. Any document layout
-----------------------
Tables are recognised by their header texts, in any column order and with
common wording differences, not by position:
  - Version / document history: Version and Date columns, plus any of
    Author / Updated by, Reviewed by, Reviewed date, Details of change /
    Service, Reason / Change reference / Description, Affected sections.
    The new row goes into the first empty row after the last filled one
    (or a new row is added), the date uses the format of the existing rows,
    and Reviewed by / Reviewed date are left empty. Without a service column
    the service names go into the change text.
  - API list: a name column (API name, Service name, Operation...) and a
    description column; S.No is continued in the same style.
  - Field tables: Field name / Element / Parameter / Path, Description,
    Required / Mandatory / M/O, Data type / Type, Size / Length, Remarks,
    S.No / No. Their heading (Request/Input, Response/Output) says which is
    which; otherwise the first is the request table and the second the
    response table.
  - Service headings: "API Name:", or on heading paragraphs also
    "Service Name:", "Operation Name:" or "API:" (setting spec.heading.prefix).
1. Document shows which history columns were recognised.

Field lists from Excel: click "Upload Excel or CSV" at the top of the
request or response table (best for long descriptions with line breaks),
or paste the cells. When the workbook has a Request and a Response sheet,
each table takes its own sheet; otherwise the first sheet with field rows.
A title above the header row is skipped. Field paths under another
...Req / ...Res root get this service's root. With
a header row the columns are matched by name in any order; without one,
they are worked out from the content (M/O = Required, numbers = Size,
string/number/date... = Data type, paths = Field name, longest text =
Description). Data type and Size are swapped back when they hold each
other's values; cells with line
breaks are kept whole; empty cells stay empty (Required and Data type are
only defaulted for fields taken from a sample message).

The file chooser opens in front of the browser; only one can be open at a
time (Browse buttons are disabled meanwhile).


16. New services look like the existing ones
--------------------------------------------
A new service is laid out like an existing service: by default the last
service, or the one you choose in "Copy layout from" (2. Services). From it
the new service gets:
  - the section layout: heading, URL line, tables and their formatting,
    the attachment icon;
  - the sample messages: the same text around the messages, the same
    request and response headers and the same error response; only the
    service name (and the Provider ID, when you give one) and the body
    fields change;
  - the way the tables are written: the data type value as the existing
    rows write it (String or string) and the root group row text.
The new section always goes at the end of the services.

17. Samples are always one attachment
-------------------------------------
The sample messages of a new or updated service go into the specification
as one notepad attachment (<Service>_Samples.txt, setting spec.samples.file)
with the sample request, sample response and error response. When the
section has the samples as text boxes under "Sample ... message" headings,
those boxes are replaced by the attachment, under one "Sample messages"
heading (setting spec.samples.heading). Samples written as text boxes in
other services are still read (for the headers of new services, search,
import into the Application generator).

18. Header field population guidance
------------------------------------
A table with APIName and ProviderID columns (e.g. S.No | APIName |
APIVersion | ProviderID | RequestType) gets one row per new service: next
S.No, the service name, APIVersion from the new samples' header (else 1.0),
the Provider ID (per service on 2. Services, else the one on 1. Document)
and the Request type (per service on 2. Services, default NA).

19. Field names, font, header values, scenarios
-----------------------------------------------
  - Field names taken from backend samples or Excel are written in proper
    case without underscores, spaces or special characters:
    emp_name -> EmpName, party_name_match -> PartyNameMatch, EMP_CODE ->
    EmpCode; VersionTag stays VersionTag (setting spec.names.properCase).
  - All text the generator writes into the document is in Arial (setting
    spec.font).
  - Per new service on 2. Services: Provider ID, Requester ID (default IB)
    and API version (default 1.0). They go into the sample headers; the API
    version also into the header field population guidance.
  - ReqTimestamp and the other timestamps in the sample headers get the
    date and time of the run, in the format of the copied service.
  - Scenarios (optional, 3. Fields, new services): add a scenario per case
    with its backend request (and response if it differs). Each scenario's
    channel request and response contain only the fields in its backend
    sample, with its values; the error response comes once at the end.
    Without scenarios all fields are used.

20. How service sections are found
----------------------------------
In this order: headings with "API Name:" (setting spec.heading.prefix);
else heading paragraphs that carry a name from the API list table; else the
heading above each "Request ... structure" table's own heading. 1. Document
says which way was used, and shows a red warning when none worked; then new
services cannot be added and Generate stops without writing anything.
"Copy layout from" is optional. Leave it on "(previous service: ...)" and
the last service in the document is copied. It shows "(no service sections
found)" when the document's service headings were not recognised.

21. Documents without section numbers or an API list
----------------------------------------------------
Layout: "API Details" chapter, one heading per service (just its name), and
under it Request Message Structure / Response Message Structure / Sample
Request and Response Message. The service headings are found from the
request tables; the common "Request & Response Headers" section is skipped.
History tables like Date | Version | Author | Reviewed By | Reviewed Date |
Change Reference work: Author gets Updated by, Reviewed By/Date stay blank,
and Change Reference follows the earlier rows ("Added new API <Service>")
when the change description is empty or just "New service added".

22. Request table not filled / only a "Sample value" column
------------------------------------------------------------
The request columns come from the service new sections are copied from. Now:
- a table whose header row has a title row above it is read correctly;
- if the last service has no request (or response) table, the last service
  that has both is used as the layout, and the page uses the other table's
  columns when one is missing;
- a "Format (Length)" column gets type and size together, e.g. string(140).
After updating, remove the service row and add it again (or open the
document again) so the request table gets its columns, then upload the
Excel file again.

23. Table of contents
---------------------
New services get their own entries in the table of contents (service and
its sub-headings, numbered like the others, e.g. 2.6, 2.6.1 ...), linked to
the new headings. Page numbers are fields: Word refreshes them when it asks
"update the fields?" on opening (answer Yes), or right-click the table of
contents > Update Field > Update page numbers only.
The API description you type on 2. Services replaces the description line
under the new service's heading, and the API URL is also changed when it is
in a table row (e.g. "API URL | https://<RootURL>/financial/...").

24. Backend Excel sheet (e.g. T24 fields from the backend team)
---------------------------------------------------------------
Application generator > 2. Samples > "Fill samples 2 and 3 from the backend
team's Excel sheet". Use the sheet as it is: no changes needed.
- Read: REQUEST / RESPONSE title rows (or sheets named Request / Response),
  the header row (Field Name, Field Label, Type & Length, Mandatory,
  Description, Multi/Sub value classification, Field Validation), and the
  Header / Details rows.
- Field Name (ORDERING.NAME) is the XML tag. "Alphanumeric 140" is split
  into type and length. Mandatory Y = mandatory.
- Fill samples 1 and 4 first: ORDERING.NAME gets the value of OrderingName
  so Build draft mapping matches them. Other fields get dummy values;
  timestamps use the format in Field Validation (MM/DD/YY HH:MM:SS:mmm).
  Response fields that "Echo back from Request" get the request value.
- Multi value fields are written twice (a repeating element).
- "0 - Success" in Field Validation sets the status path and success value;
  an "error code" field sets the reply code path.
- To keep a SOAP envelope, put <!--FIELDS--> in sample 2 or 3 where the
  fields go; otherwise the given request/response element is the root.
Names with dots are written in quotes in mapping paths (Body."ORDERING.NAME")
and in the ESQL (ref."ORDERING.NAME").
In the Specification generator (Upload Excel or CSV), the same backend sheet
gives ESB field names without dots, like underscores: ORDERING.NAME ->
OrderingName, ORD.CUST.ADDR -> OrdCustAddr. The backend name stays as it is
(ORDERING.NAME) in the mapping sheet export. A dot is a level only when the
part before it is a row of its own (party, then party.name -> Party/Name).
Header / Details rows are skipped, Y/N become M/O, and "Alphanumeric 140"
becomes Alphanumeric(140) in a Format (Length) column.
Backend sheet types: when the type cells hold backend types (Numeric(8), Numeric 8,
Alpha Numeric, Alphanumeric 140, Date Timestamp 21), the ESB data type is always String
(setting spec.backend.esbType) and the size is only the number, or blank
when there is no number. In a Format (Length) column this gives String (8),
with or without the space as in the existing services.
Separate Data Type column: when the document's tables have one Format
(Length) column, 1. Document shows "New services get a separate Data Type
column" (ticked by default). The new service's tables then get a Data Type
column (String) before Format (Length), which holds only the length (8).
Untick it to keep one column (String (8)). Existing services are not changed.

25. Fixes in 2.24
-----------------
- Cover page: "Version: 1.2" (also in a text box, or a Version document
  property) becomes the new version.
- API list: when the S.No cells are numbered by Word (no typed numbers),
  no number is typed in the new row.
- Root group row ("XReq - This group will occur only once") only when the
  copied service's tables have one; a nested group row such as
  "XReq/Details - Group Starts" is never copied into a new service.
- Samples attachment name: the copied file name with the new service name
  (Old_API_Req_Resp.txt -> New_API_Req_Resp.txt).
- Scenario samples: spec fields are matched to the backend sample by name
  without dots, underscores, capitals or wrappers (DEBITACCTNO and
  DEBIT.ACCT.NO both match DebitAcctNo). When nothing matches, all fields
  are written. ServiceName / APIName in the headers is the new service.

26. Fixes in 2.25
-----------------
- Group rows: only ServiceNameReq / ServiceNameRes at the top of the new
  tables. A group row with no fields under it (e.g. one taken over from the
  copied service, "...Req/Details - Group Starts") is left out.
- Samples: always a success response (Sample Response) built from the
  response table, plus a Business Error Response and a Technical Error
  Response. Codes come from the document's Status Codes, Technical Error
  Codes and Business Error Codes tables (first row); without them, the
  settings spec.status.success / spec.status.failure / spec.error.business /
  spec.error.technical are used (dummy defaults, change them in Settings).
  In scenarios, each scenario has its request and success response; the two
  error responses come once at the end.

27. Fixes in 2.26
-----------------
- The new response table gets the same column widths, table width and
  indent as the new request table, so both line up.
- Error samples: ErrorSrc = provider ID of the service.
  Business error (an error from the backend): ErrorCode <provider>000001,
  description "NO RECORDS FOUND", HostErrorCode E-000001 (setting
  spec.error.businessSample). Technical error: ErrorCode SYS_ERR_<provider>,
  description "Backend Error", no host error code (setting
  spec.error.technicalSample). ErrorType stays empty. Change the business
  example to a real backend error in Settings if you like.
2.27: the business error is made up per service unless the setting
spec.error.businessSample is filled: ErrorCode = provider ID + 6 digits
(the same each time for the same service), HostErrorCode = E- + the same
digits, description = first mandatory request field + MISSING
(e.g. DEBIT CURRENCY MISSING). The technical error has ErrorLongDesc only
(no ErrorShortDesc), like the real samples.
2.28: the copied service's error responses are taken out of the samples
and the Business and Technical Error Responses are always built fresh at
the end. A response counts as an error by its values (StatusCode other than
the success code, or a filled-in ErrorCode), not by its keys.
