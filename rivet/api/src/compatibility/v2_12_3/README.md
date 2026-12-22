# Historical Java API consumer

`consumer.jar` was compiled with Java 21 against the API at
`9f5ac7e21c89d9cad8ffd2d646d1df2a99a6ffcb`. Rebuilding against the 189 API class
files in the published 2.12.3 universal JAR produced the same consumer bytes and
ABI text. `provenance.json` records the source, published bundle, API class and
consumer hashes. Normal builds use the frozen consumer without downloading a release.

Normal builds never recompile this consumer. `RetiredDomainApiTest` loads the
unchanged bytecode against the current API and real PostgreSQL runtime. It checks
retired reads/actions, supported Groups reads, record accessors and the original
no-argument notifications constructor. `ApiCompatibilityTest` separately checks
all 1,552 saved class/member descriptors and generic declarations.

To reproduce into a new review directory with `JAVA_HOME` set to JDK 21:

```sh
python3 rivet/tooling/api_compatibility.py --revision 9f5ac7e21c89d9cad8ffd2d646d1df2a99a6ffcb --consumer rivet/api/src/compatibility/v2_12_3/LegacyConsumer.java --output /tmp/rivet-api-abi-review
```

To verify the published artifact as well, add `--bundle <downloaded-universal.jar>`
and `--bundle-sha256 <recorded-release-sha256>` to the same command. The tool checks
the complete bundle hash before using its API classes; it never starts the mod.

Never replace a baseline to hide an incompatible change. A later accepted
baseline belongs in a separate directory; retain supported historical consumers.
