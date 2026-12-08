# Upgrade Data Review For Darpan 3.7.1

## Scope

- Backend compare range: `v3.7.0..HEAD`
- Data directory reviewed: `data`
- Generic source data files are the source of truth for release upgrade data.
- This report lists candidate seed/config records that were added or modified in generic source data files between the compared refs.
- Do not author records directly in `upgrade-data.xml`; add or update the appropriate `runtime/component/darpan/data/*.xml` file and regenerate.

## Candidate records

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=body`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="body" defaultText="You (hopefully) just approved a command-line sign-in to your Darpan account. Here's what Darpan saw:"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=greeting`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="greeting" defaultText="Hi ${firstName},"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=guides`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="guides" defaultText="See and end your CLI sign-ins|getting-started/set-up-darpan-cli#see-and-end-your-sign-ins&#10;Approve a CLI sign-in|guides/two-factor#approve-a-cli-sign-in"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=label.computer`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="label.computer" defaultText="Computer name"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=label.ip`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="label.ip" defaultText="IP address"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=label.time`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="label.time" defaultText="Time"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=label.tool`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="label.tool" defaultText="Tool"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=next`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="next" defaultText="${smile} If you just ran ${cliName} login, you're set: the terminal has its key."/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=note`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="note" defaultText="Didn't approve it? Change your password in Darpan now (that ends this CLI's key and every other sign-in) and tell your Darpan administrator. The computer name is whatever the CLI said, so go by the time and address."/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_CLI_SIGN_IN|blockId=smile`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_CLI_SIGN_IN" blockId="smile" defaultText="The command line called, and you picked up."/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=body`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="body" defaultText="Someone (hopefully you) just signed in to your Darpan account from a device Darpan hasn't met yet. Here's what it saw:"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=greeting`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="greeting" defaultText="Hi ${firstName},"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=guides`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="guides" defaultText="Signing in with two-factor|guides/two-factor#sign-in&#10;Lockouts and session length|troubleshooting/login-and-session#lockouts-and-session-length"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=label.device`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="label.device" defaultText="Browser"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=label.ip`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="label.ip" defaultText="IP address"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=label.method`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="label.method" defaultText="Signed in with"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=label.time`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="label.time" defaultText="Time"/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=next`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="next" defaultText="${smile} If it was you, there's nothing to do, and Darpan will treat that one like a regular from now on."/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=note`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="note" defaultText="Not you? Change your password in Darpan now, which signs you out on every device, and tell your Darpan administrator."/>
```

### Added in `data/EmailCopySeedData.xml`

- Record: `darpan.email.EmailCopyBlock|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|blockId=smile`
- Element: `darpan.email.EmailCopyBlock`

```xml
<darpan.email.EmailCopyBlock emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" blockId="smile" defaultText="Airport lounge, new laptop, or a browser fresh out of the box?"/>
```

### Added in `data/QuerySeedData.xml`

- Record: `jexl.script.ScriptSource|sourceName=auditReport`
- Element: `jexl.script.ScriptSource`

```xml
<jexl.script.ScriptSource sourceName="auditReport" serviceName="query.QueryHostServices.read#AuditReportSource" description="An audit's latest morning: its run, its statements and checks, or its findings with their history (DAR-BE-458)"/>
```

### Added in `data/QuerySeedData.xml`

- Record: `moqui.security.ArtifactGroupMember|artifactGroupId=JEXL_SCRIPT_SCHEDULE|artifactTypeEnumId=AT_SERVICE|artifactName=query.QueryHostServices.deliver#QueryWebhook`
- Element: `moqui.security.ArtifactGroupMember`

```xml
<moqui.security.ArtifactGroupMember artifactGroupId="JEXL_SCRIPT_SCHEDULE" artifactName="query.QueryHostServices.deliver#QueryWebhook" nameIsPattern="N" artifactTypeEnumId="AT_SERVICE" inheritAuthz="Y"/>
```

### Added in `data/QuerySeedData.xml`

- Record: `moqui.security.ArtifactGroupMember|artifactGroupId=JEXL_SOURCES|artifactTypeEnumId=AT_SERVICE|artifactName=query.QueryHostServices.read#AuditReportSource`
- Element: `moqui.security.ArtifactGroupMember`

```xml
<moqui.security.ArtifactGroupMember artifactGroupId="JEXL_SOURCES" artifactName="query.QueryHostServices.read#AuditReportSource" nameIsPattern="N" artifactTypeEnumId="AT_SERVICE" inheritAuthz="N"/>
```

### Added in `data/SourceSystemConnectorSeedDataFields.xml`

- Record: `darpan.reconciliation.SourceSystemConnectorField|systemEnumId=OMS_GQL|fieldPath=$.records[*].completedLineIds`
- Element: `darpan.reconciliation.SourceSystemConnectorField`

```xml
<darpan.reconciliation.SourceSystemConnectorField systemEnumId="OMS_GQL" fieldPath="$.records[*].completedLineIds" label="Shipped line IDs" fieldType="string" sequenceNum="14" description="DAR-BE-457: comma-joined Shopify line ids (items' externalId) HotWax has finished shipping: at least one item ITEM_COMPLETED and every other ITEM_COMPLETED or ITEM_CANCELLED, so a split line still shipping is not claimed. Derived from the items read by order id when a rule reads it. Compared against Shopify closedLineIds (closedLineIds contains all completedLineIds)."/>
```

### Added in `data/SourceSystemConnectorSeedDataFields.xml`

- Record: `darpan.reconciliation.SourceSystemConnectorField|systemEnumId=SHOPIFY|fieldPath=$.records[*].closedLineIds`
- Element: `darpan.reconciliation.SourceSystemConnectorField`

```xml
<darpan.reconciliation.SourceSystemConnectorField systemEnumId="SHOPIFY" fieldPath="$.records[*].closedLineIds" label="Fulfilled line IDs" fieldType="String" sequenceNum="13" description="DAR-BE-457: comma-joined ids of the order's lines with nothing left to fulfil (unfulfilledQuantity 0) or that Shopify never fulfils (requiresShipping false). Needs the extract option withLineItems; without it, or when a line's open quantity is unknown, it is null and claims nothing. Each HotWax completedLineIds id must be among them (closedLineIds contains all completedLineIds)."/>
```

### Added in `data/TwoFactorSeedData.xml`

- Record: `moqui.basic.email.EmailTemplate|emailTemplateId=DARPAN_CLI_SIGN_IN|emailServerId=SYSTEM`
- Element: `moqui.basic.email.EmailTemplate`

```xml
<moqui.basic.email.EmailTemplate emailTemplateId="DARPAN_CLI_SIGN_IN" description="Darpan CLI sign-in approved notice" emailServerId="SYSTEM" webappName="webroot" sendPartial="Y" subject="A CLI sign-in to your Darpan account was approved" fromAddress="${System.getenv('DARPAN_MAIL_FROM') ?: 'support@drpn.ai'}" fromName="Darpan" bodyScreenLocation="component://darpan/screen/email/CliSignIn.xml"/>
```

### Added in `data/TwoFactorSeedData.xml`

- Record: `moqui.basic.email.EmailTemplate|emailTemplateId=DARPAN_NEW_DEVICE_SIGN_IN|emailServerId=SYSTEM`
- Element: `moqui.basic.email.EmailTemplate`

```xml
<moqui.basic.email.EmailTemplate emailTemplateId="DARPAN_NEW_DEVICE_SIGN_IN" description="Darpan new-device sign-in notice" emailServerId="SYSTEM" webappName="webroot" sendPartial="Y" subject="New sign-in to your Darpan account" fromAddress="${System.getenv('DARPAN_MAIL_FROM') ?: 'support@drpn.ai'}" fromName="Darpan" bodyScreenLocation="component://darpan/screen/email/NewDeviceSignIn.xml"/>
```

## Recommended operator review

- Confirm every candidate record truly needs to be loaded for the target environment.
- Keep final upgrade records reflected in the appropriate generic source data file, such as a type, security, mapping, job, or system-message seed file.
- Prefer keeping changes in the existing domain seed file unless the release needs a distinct generic setup bundle.
- State the final operator action in `release-notes.md` and `release-checklist.md`.

## Decision

- All 27 candidates are kept and are the 27 records of `data/upgrade-data.xml` and `data/releases/3.7.1/upgrade-data.xml`: 2 email templates and 20 copy blocks (DAR-BE-459), the `auditReport` source with its `JEXL_SOURCES` member and the `JEXL_SCRIPT_SCHEDULE` member for `deliver#QueryWebhook` (DAR-BE-458), and 2 connector fields (DAR-BE-457).
- Ordering: the generator sorts by entity name, so the copy blocks load before their two templates. Safe: `EmailCopyBlock`'s relationship to `EmailTemplate` is `one-nofk` (no database foreign key). The ScriptSource and ArtifactGroupMember rows name groups and services that exist; the connector fields name connectors that exist.
- darpan-hotwax's `OMS_NETSUITE_RECON_REPORT_POST_V1` loads by the boot's darpan-seed load from darpan-hotwax, not by this pack.
- No migration.
