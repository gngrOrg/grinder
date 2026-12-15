package grinder

import com.google.gson.JsonParser
import java.io.{BufferedInputStream, ByteArrayOutputStream, PrintStream}
import java.net.{InetSocketAddress, Socket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.nio.file.attribute.FileTime
import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters._

class GrinderHttpServerTest extends AnyFunSpec with Matchers {

  private def withServer[T](config: ServeConfig)(fn: (GrinderHttpServer, HttpClient) => T): T = {
    val server = new GrinderHttpServer(config)
    server.start()
    val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    try {
      fn(server, client)
    } finally {
      try client.close() finally server.stop(0)
    }
  }

  private def httpGet(client: HttpClient, url: String): HttpResponse[Array[Byte]] = {
    val req = HttpRequest.newBuilder(URI.create(url)).GET().build()
    client.send(req, HttpResponse.BodyHandlers.ofByteArray())
  }

  private def httpHead(client: HttpClient, url: String): HttpResponse[Array[Byte]] = {
    val req = HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build()
    client.send(req, HttpResponse.BodyHandlers.ofByteArray())
  }

  private def httpMethod(client: HttpClient, method: String, url: String): HttpResponse[Array[Byte]] = {
    val req = HttpRequest.newBuilder(URI.create(url)).method(method, HttpRequest.BodyPublishers.noBody()).build()
    client.send(req, HttpResponse.BodyHandlers.ofByteArray())
  }

  private def parseJson(bytes: Array[Byte]) = {
    new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject
  }

  private def readHttpResponseOnSocket(in: BufferedInputStream): (Int, Map[String, String], Array[Byte]) = {
    val headerBuf = new ByteArrayOutputStream()
    var prev3 = -1
    var prev2 = -1
    var prev1 = -1
    var done = false
    while (!done) {
      val b = in.read()
      if (b == -1) {
        throw new IllegalStateException("Unexpected EOF while reading HTTP headers")
      }
      headerBuf.write(b)
      if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
        done = true
      } else {
        prev3 = prev2
        prev2 = prev1
        prev1 = b
      }
    }

    val headerText = new String(headerBuf.toByteArray, StandardCharsets.ISO_8859_1)
    val lines = headerText.split("\r\n").filter(_.nonEmpty)
    val statusParts = lines.head.split("\\s+", 3)
    val status = statusParts(1).toInt

    val headers = lines.tail.flatMap { line =>
      val idx = line.indexOf(':')
      if (idx > 0) {
        Some(line.substring(0, idx).trim.toLowerCase -> line.substring(idx + 1).trim)
      } else {
        None
      }
    }.toMap

    val contentLength = headers.get("content-length").map(_.toInt).getOrElse(0)
    val body = new Array[Byte](contentLength)
    var offset = 0
    while (offset < contentLength) {
      val read = in.read(body, offset, contentLength - offset)
      if (read == -1) {
        throw new IllegalStateException(s"Unexpected EOF reading body: expected $contentLength, got $offset")
      }
      offset += read
    }

    (status, headers, body)
  }

  describe("GrinderHttpServer Suites & Manifest") {

    it("should serve /api/suites and /api/manifest.json matching CssReftestXmlParser parity and invalidate cache on change") {
      val tempDir = Files.createTempDirectory("grinder-http-manifest-test")
      try {
        val suiteDir = tempDir.resolve("suite")
        val xhtmlDir = suiteDir.resolve("xhtml1")
        val reportDir = tempDir.resolve("reports")
        Files.createDirectories(xhtmlDir)
        Files.createDirectories(reportDir)

        val initialToc =
          <html xmlns="http://www.w3.org/1999/xhtml">
            <body>
              <table>
                <tbody>
                  <tr>
                    <td title="Valid Test"><a href="valid-001.xht">Valid Test</a></td>
                    <td><a href="reference/valid-001-ref.xht">=</a></td>
                    <td><abbr title="Requires Ahem font">ahem</abbr></td>
                  </tr>
                </tbody>
                <tbody>
                  <tr>
                    <td title="Skipped Interactive"><a href="skip-001.xht">Skipped</a></td>
                    <td><a href="reference/skip-001-ref.xht">=</a></td>
                    <td><abbr title="Interactive">interact</abbr></td>
                  </tr>
                </tbody>
              </table>
            </body>
          </html>
        val tocPath = xhtmlDir.resolve("reftest-toc.xht")
        scala.xml.XML.save(tocPath.toAbsolutePath.toString, initialToc, enc = "utf-8")

        val config = ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir)
        withServer(config) { (server, client) =>
          val suitesResp = httpGet(client, s"${server.baseUrl}/api/suites")
          suitesResp.statusCode() should be(200)
          suitesResp.headers().firstValue("Content-Type").orElse("") should be("application/json; charset=utf-8")
          val suitesJson = parseJson(suitesResp.body())
          val suitesArr = suitesJson.getAsJsonArray("suites")
          suitesArr.size() should be(1)
          suitesArr.get(0).getAsJsonObject.get("id").getAsString should be("css21")
          suitesArr.get(0).getAsJsonObject.get("manifestUrl").getAsString should be("/api/suites/css21/manifest.json")

          val manifestResp1 = httpGet(client, s"${server.baseUrl}/api/suites/css21/manifest.json")
          val manifestResp2 = httpGet(client, s"${server.baseUrl}/api/manifest.json")
          manifestResp1.statusCode() should be(200)
          manifestResp2.statusCode() should be(200)
          manifestResp1.body() should be(manifestResp2.body())

          val m = parseJson(manifestResp1.body())
          m.get("schemaVersion").getAsInt should be(1)
          m.get("suite").getAsString should be("css21")
          m.get("baseUrl").getAsString should be("/suites/css21/")
          m.get("dpi").getAsInt should be(96)
          val vp = m.getAsJsonObject("defaultViewport")
          vp.get("width").getAsInt should be(800)
          vp.get("height").getAsInt should be(800)
          val cmp = m.getAsJsonObject("comparison")
          cmp.get("mode").getAsString should be("grinder-fuzzy")
          cmp.get("channelThreshold").getAsInt should be(10)
          cmp.get("failureThreshold").getAsInt should be(25)
          cmp.get("failureScale").getAsDouble should be(1.0d)

          val testsArr = m.getAsJsonArray("tests")
          testsArr.size() should be(1)
          val t0 = testsArr.get(0).getAsJsonObject
          t0.get("id").getAsString should be("valid-001.xht")
          t0.get("testPath").getAsString should be("valid-001.xht")
          val refs0 = t0.getAsJsonArray("refs")
          refs0.size() should be(1)
          refs0.get(0).getAsJsonObject.get("path").getAsString should be("reference/valid-001-ref.xht")
          refs0.get(0).getAsJsonObject.get("relation").getAsString should be("match")
          t0.getAsJsonArray("flags").get(0).getAsString should be("ahem")

          // Unknown suite returns 404
          val unknownResp = httpGet(client, s"${server.baseUrl}/api/suites/unknown/manifest.json")
          unknownResp.statusCode() should be(404)

          // Modify reftest-toc.xht and bump mtime to verify cache invalidation
          val updatedToc =
            <html xmlns="http://www.w3.org/1999/xhtml">
              <body>
                <table>
                  <tbody>
                    <tr>
                      <td title="Valid Test"><a href="valid-001.xht">Valid Test</a></td>
                      <td><a href="reference/valid-001-ref.xht">=</a></td>
                      <td></td>
                    </tr>
                  </tbody>
                  <tbody>
                    <tr>
                      <td title="Valid Test 2"><a href="valid-002.xht">Valid Test 2</a></td>
                      <td><a href="reference/valid-002-ref.xht">=</a></td>
                      <td><abbr title="Requires font">font</abbr></td>
                    </tr>
                  </tbody>
                </table>
              </body>
            </html>
          val oldMod = Files.getLastModifiedTime(tocPath).toMillis
          scala.xml.XML.save(tocPath.toAbsolutePath.toString, updatedToc, enc = "utf-8")
          Files.setLastModifiedTime(tocPath, FileTime.fromMillis(oldMod + 2000L))

          val updatedManifest = parseJson(httpGet(client, s"${server.baseUrl}/api/manifest.json").body())
          val updatedTests = updatedManifest.getAsJsonArray("tests")
          updatedTests.size() should be(2)
          updatedTests.get(1).getAsJsonObject.get("id").getAsString should be("valid-002.xht")
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should load manifest from explicit --testCases XML and return 404 when no manifest source exists") {
      val tempDir = Files.createTempDirectory("grinder-http-testcases-test")
      try {
        val suiteDir = tempDir.resolve("empty-suite")
        val reportDir = tempDir.resolve("reports")
        Files.createDirectories(suiteDir)
        Files.createDirectories(reportDir)

        val casesXml =
          <tests>
            <test id="alpha.xht">
              <test-title>Alpha</test-title>
              <test-href>alpha.xht</test-href>
              <reference-value>=</reference-value>
              <reference-href>alpha-ref.xht</reference-href>
              <flags><flag>may</flag></flags>
            </test>
          </tests>
        val casesFile = tempDir.resolve("custom-cases.xml")
        scala.xml.XML.save(casesFile.toAbsolutePath.toString, casesXml, enc = "utf-8")

        val withCases = ServeConfig(
          port = 0,
          suiteDir = suiteDir,
          reportDir = reportDir,
          testCasesFile = Some(casesFile)
        )
        withServer(withCases) { (server, client) =>
          val resp = httpGet(client, s"${server.baseUrl}/api/manifest.json")
          resp.statusCode() should be(200)
          val tests = parseJson(resp.body()).getAsJsonArray("tests")
          tests.size() should be(1)
          tests.get(0).getAsJsonObject.get("id").getAsString should be("alpha.xht")
        }

        // Missing manifest source when testCasesFile points to a deleted file
        Files.delete(casesFile)
        withServer(withCases) { (server, client) =>
          val resp = httpGet(client, s"${server.baseUrl}/api/manifest.json")
          resp.statusCode() should be(404)
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }
  }

  describe("GrinderHttpServer Baselines") {

    it("should list, sort, filter, exclude checkChange, project results.json, and invalidate cache") {
      val tempDir = Files.createTempDirectory("grinder-http-baselines-test")
      try {
        val suiteDir = tempDir.resolve("suite")
        val reportDir = tempDir.resolve("reports")
        val missingBaselineDir = tempDir.resolve("missing-baselines")
        Files.createDirectories(suiteDir)
        Files.createDirectories(reportDir)

        // Empty reportDir and missing baselineDir initially
        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir, baselineDir = missingBaselineDir)) { (server, client) =>
          val emptyResp = httpGet(client, s"${server.baseUrl}/api/baselines")
          emptyResp.statusCode() should be(200)
          val emptyJson = parseJson(emptyResp.body())
          emptyJson.get("latest").isJsonNull should be(true)
          emptyJson.getAsJsonArray("official").size() should be(0)
          emptyJson.getAsJsonArray("baselines").size() should be(0)

          httpGet(client, s"${server.baseUrl}/api/baselines/latest/results.json").statusCode() should be(404)
          httpGet(client, s"${server.baseUrl}/api/baselines/official/gngr/results.json").statusCode() should be(404)
          httpGet(client, s"${server.baseUrl}/api/baselines/official/results.json").statusCode() should be(404)
        }

        // Older gngr run
        val run1 = reportDir.resolve("20261213-100000")
        Files.createDirectories(run1)
        Files.writeString(
          run1.resolve("results.json"),
          """{
            |  "meta": { "browser": "gngr", "startDate": "2026-12-13", "timeTaken": 1000 },
            |  "css21-reftests": {
            |    "totalCount": 2,
            |    "selectedCount": 2,
            |    "results": [
            |      { "id": "b.xht", "pass": false },
            |      { "id": "a.xht", "pass": true }
            |    ]
            |  }
            |}""".stripMargin,
          StandardCharsets.UTF_8
        )

        // Newer firefox run
        val run2 = reportDir.resolve("20261214-180813")
        Files.createDirectories(run2)
        Files.writeString(
          run2.resolve("results.json"),
          """{
            |  "meta": { "browser": "firefox", "startDate": "2026-12-14", "timeTaken": 900 },
            |  "css21-reftests": {
            |    "totalCount": 2,
            |    "selectedCount": 2,
            |    "results": [
            |      { "id": "a.xht", "pass": true },
            |      { "id": "b.xht", "pass": true }
            |    ]
            |  }
            |}""".stripMargin,
          StandardCharsets.UTF_8
        )

        // Even newer checkChange-only run (must be excluded)
        val run3Change = reportDir.resolve("20261215-010000")
        Files.createDirectories(run3Change)
        Files.writeString(
          run3Change.resolve("results.json"),
          """{
            |  "meta": { "browser": "gngr", "startDate": "2026-12-15", "timeTaken": 100 },
            |  "change-tests": {
            |    "totalCount": 1,
            |    "results": [ { "id": "c.html", "change": false } ]
            |  }
            |}""".stripMargin,
          StandardCharsets.UTF_8
        )

        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir, baselineDir = missingBaselineDir)) { (server, client) =>
          val listResp = httpGet(client, s"${server.baseUrl}/api/baselines")
          listResp.statusCode() should be(200)
          val listJson = parseJson(listResp.body())
          listJson.get("latest").getAsString should be("20261214-180813")
          val arr = listJson.getAsJsonArray("baselines")
          arr.size() should be(2)

          val b0 = arr.get(0).getAsJsonObject
          b0.get("runId").getAsString should be("20261214-180813")
          b0.get("timestamp").getAsString should be("2026-12-14T18:08:13Z")
          b0.get("browser").getAsString should be("firefox")
          b0.get("passCount").getAsInt should be(2)
          b0.get("totalCount").getAsInt should be(2)
          b0.get("resultsUrl").getAsString should be("/api/baselines/20261214-180813/results.json")

          val b1 = arr.get(1).getAsJsonObject
          b1.get("runId").getAsString should be("20261213-100000")
          b1.get("timestamp").getAsString should be("2026-12-13T10:00:00Z")
          b1.get("browser").getAsString should be("gngr")
          b1.get("passCount").getAsInt should be(1)
          b1.get("totalCount").getAsInt should be(2)

          // Filter by browser
          val gngrList = parseJson(httpGet(client, s"${server.baseUrl}/api/baselines?browser=gngr").body())
          gngrList.get("latest").getAsString should be("20261213-100000")
          gngrList.getAsJsonArray("baselines").size() should be(1)

          // Latest results projection
          val latestRes = parseJson(httpGet(client, s"${server.baseUrl}/api/baselines/latest/results.json").body())
          latestRes.get("runId").getAsString should be("20261214-180813")
          latestRes.get("browser").getAsString should be("firefox")
          latestRes.getAsJsonObject("results").get("a.xht").getAsString should be("PASS")
          latestRes.getAsJsonObject("results").get("b.xht").getAsString should be("PASS")

          // Specific run results projection
          val run1Res = parseJson(httpGet(client, s"${server.baseUrl}/api/baselines/20261213-100000/results.json").body())
          run1Res.get("runId").getAsString should be("20261213-100000")
          run1Res.get("browser").getAsString should be("gngr")
          run1Res.getAsJsonObject("results").get("a.xht").getAsString should be("PASS")
          run1Res.getAsJsonObject("results").get("b.xht").getAsString should be("FAIL")

          // Latest filtered by browser
          val latestGngr = parseJson(
            httpGet(client, s"${server.baseUrl}/api/baselines/latest/results.json?browser=gngr").body()
          )
          latestGngr.get("runId").getAsString should be("20261213-100000")

          // checkChange runId and missing runId return 404
          httpGet(client, s"${server.baseUrl}/api/baselines/20261215-010000/results.json").statusCode() should be(404)
          httpGet(client, s"${server.baseUrl}/api/baselines/does-not-exist/results.json").statusCode() should be(404)

          // Update run1 results.json and bump mtime -> cache must refresh
          val run1ResultsPath = run1.resolve("results.json")
          val prevMod = Files.getLastModifiedTime(run1ResultsPath).toMillis
          Files.writeString(
            run1ResultsPath,
            """{
              |  "meta": { "browser": "gngr", "startDate": "2026-12-13", "timeTaken": 1000 },
              |  "css21-reftests": {
              |    "totalCount": 2,
              |    "selectedCount": 2,
              |    "results": [
              |      { "id": "a.xht", "pass": true },
              |      { "id": "b.xht", "pass": true }
              |    ]
              |  }
              |}""".stripMargin,
            StandardCharsets.UTF_8
          )
          Files.setLastModifiedTime(run1ResultsPath, FileTime.fromMillis(prevMod + 2000L))

          val refreshedRun1 = parseJson(
            httpGet(client, s"${server.baseUrl}/api/baselines/20261213-100000/results.json").body()
          )
          refreshedRun1.getAsJsonObject("results").get("b.xht").getAsString should be("PASS")
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should serve checked-in multi-browser official baselines, filter, alias, reject traversal, and reflect live updates") {
      val tempDir = Files.createTempDirectory("grinder-http-official-baselines-test")
      try {
        val suiteDir = tempDir.resolve("suite")
        val reportDir = tempDir.resolve("reports")
        val baselineDir = tempDir.resolve("grinderBaselines")
        val gngrDir = baselineDir.resolve("gngr")
        val firefoxDir = baselineDir.resolve("firefox")
        val changeDir = baselineDir.resolve("changeTests")
        val gitDir = baselineDir.resolve(".git")
        Files.createDirectories(suiteDir)
        Files.createDirectories(reportDir)
        Files.createDirectories(gngrDir)
        Files.createDirectories(firefoxDir)
        Files.createDirectories(changeDir)
        Files.createDirectories(gitDir)

        // Directory name ("gngr") is authoritative even if meta.browser differs
        Files.writeString(
          gngrDir.resolve("results.json"),
          """{
            |  "meta": { "browser": "gngr-headless", "startDate": "2026-12-14", "timeTaken": 1200 },
            |  "css21-reftests": {
            |    "totalCount": 2,
            |    "selectedCount": 2,
            |    "results": [
            |      { "id": "z-index-abspos-001.xht", "pass": true },
            |      { "id": "contain-layout-stacking-context-001.xht", "pass": false }
            |    ]
            |  }
            |}""".stripMargin,
          StandardCharsets.UTF_8
        )

        Files.writeString(
          firefoxDir.resolve("results.json"),
          """{
            |  "meta": { "browser": "firefox", "startDate": "2026-12-14", "timeTaken": 800 },
            |  "css21-reftests": {
            |    "totalCount": 2,
            |    "selectedCount": 2,
            |    "results": [
            |      { "id": "z-index-abspos-001.xht", "pass": true },
            |      { "id": "contain-layout-stacking-context-001.xht", "pass": true }
            |    ]
            |  }
            |}""".stripMargin,
          StandardCharsets.UTF_8
        )

        // Non-css21 change-tests directory must be excluded from official baselines
        Files.writeString(
          changeDir.resolve("results.json"),
          """{
            |  "meta": { "browser": "gngr", "startDate": "2026-12-14", "timeTaken": 100 },
            |  "change-tests": {
            |    "totalCount": 1,
            |    "results": [ { "id": "c.html", "change": false } ]
            |  }
            |}""".stripMargin,
          StandardCharsets.UTF_8
        )

        // Also add an archived run to verify both official and baselines coexist and filter together
        val archivedRun = reportDir.resolve("20261214-185517")
        Files.createDirectories(archivedRun)
        Files.writeString(
          archivedRun.resolve("results.json"),
          """{
            |  "meta": { "browser": "gngr", "startDate": "2026-12-14", "timeTaken": 500 },
            |  "css21-reftests": {
            |    "totalCount": 2,
            |    "selectedCount": 2,
            |    "results": [
            |      { "id": "z-index-abspos-001.xht", "pass": true },
            |      { "id": "contain-layout-stacking-context-001.xht", "pass": false }
            |    ]
            |  }
            |}""".stripMargin,
          StandardCharsets.UTF_8
        )

        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir, baselineDir = baselineDir)) { (server, client) =>
          val listJson = parseJson(httpGet(client, s"${server.baseUrl}/api/baselines").body())
          listJson.get("latest").getAsString should be("20261214-185517")
          val officialArr = listJson.getAsJsonArray("official")
          officialArr.size() should be(2)

          val o0 = officialArr.get(0).getAsJsonObject
          o0.get("browser").getAsString should be("firefox")
          o0.get("timestamp").getAsString should be("2026-12-14")
          o0.get("passCount").getAsInt should be(2)
          o0.get("totalCount").getAsInt should be(2)
          o0.get("resultsUrl").getAsString should be("/api/baselines/official/firefox/results.json")

          val o1 = officialArr.get(1).getAsJsonObject
          o1.get("browser").getAsString should be("gngr")
          o1.get("timestamp").getAsString should be("2026-12-14")
          o1.get("passCount").getAsInt should be(1)
          o1.get("totalCount").getAsInt should be(2)
          o1.get("resultsUrl").getAsString should be("/api/baselines/official/gngr/results.json")

          listJson.getAsJsonArray("baselines").size() should be(1)

          // ?browser=firefox filters both official and baselines
          val filteredFirefox = parseJson(httpGet(client, s"${server.baseUrl}/api/baselines?browser=firefox").body())
          filteredFirefox.get("latest").isJsonNull should be(true)
          filteredFirefox.getAsJsonArray("official").size() should be(1)
          filteredFirefox.getAsJsonArray("official").get(0).getAsJsonObject.get("browser").getAsString should be("firefox")
          filteredFirefox.getAsJsonArray("baselines").size() should be(0)

          // Fetch specific official browser baseline (including case-insensitive lookup)
          val gngrResp = httpGet(client, s"${server.baseUrl}/api/baselines/official/gngr/results.json")
          gngrResp.statusCode() should be(200)
          val gngrJson = parseJson(gngrResp.body())
          gngrJson.get("runId").getAsString should be("official/gngr")
          gngrJson.get("kind").getAsString should be("official")
          gngrJson.get("browser").getAsString should be("gngr")
          gngrJson.get("passCount").getAsInt should be(1)
          gngrJson.get("totalCount").getAsInt should be(2)
          gngrJson.getAsJsonObject("results").get("z-index-abspos-001.xht").getAsString should be("PASS")
          gngrJson.getAsJsonObject("results").get("contain-layout-stacking-context-001.xht").getAsString should be("FAIL")

          httpGet(client, s"${server.baseUrl}/api/baselines/official/GNGR/results.json").statusCode() should be(200)
          httpGet(client, s"${server.baseUrl}/api/baselines/official/changeTests/results.json").statusCode() should be(404)
          httpGet(client, s"${server.baseUrl}/api/baselines/official/missing/results.json").statusCode() should be(404)

          // HEAD and 405 checks on official endpoints
          val headOfficial = httpHead(client, s"${server.baseUrl}/api/baselines/official/gngr/results.json")
          headOfficial.statusCode() should be(200)
          headOfficial.headers().firstValue("Content-Length").orElse("") should be(gngrResp.body().length.toString)
          headOfficial.body().length should be(0)

          val postOfficial = httpMethod(client, "POST", s"${server.baseUrl}/api/baselines/official/gngr/results.json")
          postOfficial.statusCode() should be(405)
          postOfficial.headers().firstValue("Allow").orElse("") should be("GET, HEAD")

          // Path traversal rejected on official browser segment
          httpGet(client, s"${server.baseUrl}/api/baselines/official/%2e%2e/results.json").statusCode() should be(403)

          // Convenience alias: ?browser= selects browser, missing ?browser returns 400 when multiple exist
          val aliasFirefox = parseJson(
            httpGet(client, s"${server.baseUrl}/api/baselines/official/results.json?browser=firefox").body()
          )
          aliasFirefox.get("runId").getAsString should be("official/firefox")
          httpGet(client, s"${server.baseUrl}/api/baselines/official/results.json?browser=missing").statusCode() should be(404)
          httpGet(client, s"${server.baseUrl}/api/baselines/official/results.json").statusCode() should be(400)

          // Live freshness without restart: update gngr, delete firefox, add webkit
          val gngrFile = gngrDir.resolve("results.json")
          val oldMod = Files.getLastModifiedTime(gngrFile).toMillis
          Files.writeString(
            gngrFile,
            """{
              |  "meta": { "browser": "gngr", "startDate": "2026-12-15", "timeTaken": 1100 },
              |  "css21-reftests": {
              |    "totalCount": 2,
              |    "selectedCount": 2,
              |    "results": [
              |      { "id": "z-index-abspos-001.xht", "pass": true },
              |      { "id": "contain-layout-stacking-context-001.xht", "pass": true }
              |    ]
              |  }
              |}""".stripMargin,
            StandardCharsets.UTF_8
          )
          Files.setLastModifiedTime(gngrFile, FileTime.fromMillis(oldMod + 2000L))
          better.files.File(firefoxDir).delete()

          val refreshedGngr = parseJson(httpGet(client, s"${server.baseUrl}/api/baselines/official/gngr/results.json").body())
          refreshedGngr.get("passCount").getAsInt should be(2)
          refreshedGngr.getAsJsonObject("results").get("contain-layout-stacking-context-001.xht").getAsString should be("PASS")
          httpGet(client, s"${server.baseUrl}/api/baselines/official/firefox/results.json").statusCode() should be(404)

          // Now only 1 official baseline exists -> alias without ?browser returns 200
          val soleAlias = parseJson(httpGet(client, s"${server.baseUrl}/api/baselines/official/results.json").body())
          soleAlias.get("runId").getAsString should be("official/gngr")

          // Adding a new browser appears immediately
          val webkitDir = baselineDir.resolve("webkit")
          Files.createDirectories(webkitDir)
          Files.writeString(
            webkitDir.resolve("results.json"),
            """{
              |  "meta": { "browser": "webkit", "startDate": "2026-12-15" },
              |  "css21-reftests": {
              |    "totalCount": 1,
              |    "results": [ { "id": "z-index-abspos-001.xht", "pass": true } ]
              |  }
              |}""".stripMargin,
            StandardCharsets.UTF_8
          )
          val updatedOfficial = parseJson(httpGet(client, s"${server.baseUrl}/api/baselines").body()).getAsJsonArray("official")
          updatedOfficial.size() should be(2)
          updatedOfficial.get(1).getAsJsonObject.get("browser").getAsString should be("webkit")
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }
  }

  describe("GrinderHttpServer Static Serving, Security & Keep-Alive") {

    it("should serve static suite and report files with accurate MIME types and HEAD support") {
      val tempDir = Files.createTempDirectory("grinder-http-static-test")
      try {
        // Test xhtml1 nested layout
        val suiteDir = tempDir.resolve("suite")
        val xhtmlDir = suiteDir.resolve("xhtml1")
        val refDir = xhtmlDir.resolve("reference")
        val reportDir = tempDir.resolve("reports")
        val runDir = reportDir.resolve("20261214-120000")
        Files.createDirectories(refDir)
        Files.createDirectories(runDir)

        val xhtBytes = "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body/></html>".getBytes(StandardCharsets.UTF_8)
        Files.write(xhtmlDir.resolve("test.xht"), xhtBytes)
        Files.writeString(refDir.resolve("page.html"), "<html></html>", StandardCharsets.UTF_8)
        Files.writeString(xhtmlDir.resolve("style.css"), "body { color: red; }", StandardCharsets.UTF_8)
        Files.writeString(xhtmlDir.resolve("script.js"), "console.log(1);", StandardCharsets.UTF_8)
        Files.write(xhtmlDir.resolve("img.png"), Array[Byte](1, 2, 3, 4))
        Files.writeString(xhtmlDir.resolve("icon.svg"), "<svg/>", StandardCharsets.UTF_8)
        Files.write(xhtmlDir.resolve("font.woff2"), Array[Byte](5, 6, 7))
        Files.writeString(runDir.resolve("report.html"), "<html>report</html>", StandardCharsets.UTF_8)
        Files.writeString(runDir.resolve("results.json"), """{"meta":{},"css21-reftests":{"results":[]}}""", StandardCharsets.UTF_8)

        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir)) { (server, client) =>
          val expectedTypes = Seq(
            "/suites/css21/test.xht" -> "application/xhtml+xml",
            "/suites/css21/reference/page.html" -> "text/html",
            "/suites/css21/style.css" -> "text/css",
            "/suites/css21/script.js" -> "application/javascript",
            "/suites/css21/img.png" -> "image/png",
            "/suites/css21/icon.svg" -> "image/svg+xml",
            "/suites/css21/font.woff2" -> "font/woff2",
            "/reports/20261214-120000/report.html" -> "text/html",
            "/reports/20261214-120000/results.json" -> "application/json"
          )

          expectedTypes.foreach { case (path, expectedMime) =>
            val resp = httpGet(client, s"${server.baseUrl}$path")
            resp.statusCode() should be(200)
            resp.headers().firstValue("Content-Type").orElse("") should be(expectedMime)
          }

          val headResp = httpHead(client, s"${server.baseUrl}/suites/css21/test.xht")
          headResp.statusCode() should be(200)
          headResp.headers().firstValue("Content-Type").orElse("") should be("application/xhtml+xml")
          headResp.headers().firstValue("Content-Length").orElse("") should be(xhtBytes.length.toString)
          headResp.body().length should be(0)
        }

        // Test flat suite layout (no xhtml1 subdir)
        val flatSuiteDir = tempDir.resolve("flat-suite")
        Files.createDirectories(flatSuiteDir)
        Files.writeString(flatSuiteDir.resolve("flat.xht"), "<html/>", StandardCharsets.UTF_8)
        withServer(ServeConfig(port = 0, suiteDir = flatSuiteDir, reportDir = reportDir)) { (server, client) =>
          val resp = httpGet(client, s"${server.baseUrl}/suites/css21/flat.xht")
          resp.statusCode() should be(200)
          resp.headers().firstValue("Content-Type").orElse("") should be("application/xhtml+xml")
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should honor sidecar .headers and __dir__.headers while filtering framing headers and outside symlinks") {
      val tempDir = Files.createTempDirectory("grinder-http-sidecar-headers-test")
      try {
        val suiteDir = tempDir.resolve("suite")
        val xhtmlDir = suiteDir.resolve("xhtml1")
        val subDir = xhtmlDir.resolve("support")
        val reportDir = tempDir.resolve("reports")
        val outsideHeaders = tempDir.resolve("outside.headers")
        Files.createDirectories(subDir)
        Files.createDirectories(reportDir)

        Files.writeString(outsideHeaders, "X-Leaked: secret\r\nContent-Type: text/plain\r\n", StandardCharsets.UTF_8)

        val cssBytes = "body { color: green; }".getBytes(StandardCharsets.UTF_8)
        Files.writeString(xhtmlDir.resolve("__dir__.headers"), "X-Dir-Scope: root\r\nContent-Language: en\r\n", StandardCharsets.UTF_8)
        Files.writeString(subDir.resolve("__dir__.headers"), "X-Sub-Scope: support\r\nContent-Type: text/css; charset=utf-8\r\n", StandardCharsets.UTF_8)

        Files.write(subDir.resolve("inherited.css"), cssBytes)
        Files.write(subDir.resolve("at-charset.css"), cssBytes)
        Files.writeString(
          subDir.resolve("at-charset.css.headers"),
          """Content-Type: text/css; charset=iso-8859-15
            |Link: <helper.css>; rel=stylesheet
            |Link: <other.css>; rel=preload
            |Content-Length: 9999
            |Connection: close
            |Transfer-Encoding: chunked
            |""".stripMargin,
          StandardCharsets.UTF_8
        )

        Files.writeString(xhtmlDir.resolve("plain.txt"), "hello", StandardCharsets.UTF_8)
        Files.createSymbolicLink(xhtmlDir.resolve("plain.txt.headers"), outsideHeaders)

        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir)) { (server, client) =>
          // Directory-level __dir__.headers inheritance
          val inheritedResp = httpGet(client, s"${server.baseUrl}/suites/css21/support/inherited.css")
          inheritedResp.statusCode() should be(200)
          inheritedResp.headers().firstValue("Content-Type").orElse("") should be("text/css; charset=utf-8")
          inheritedResp.headers().firstValue("X-Dir-Scope").orElse("") should be("root")
          inheritedResp.headers().firstValue("X-Sub-Scope").orElse("") should be("support")
          inheritedResp.headers().firstValue("Content-Language").orElse("") should be("en")

          // Per-file .headers overrides Content-Type, adds multi-value Link, and ignores framing headers
          Seq(
            httpGet(client, s"${server.baseUrl}/suites/css21/support/at-charset.css"),
            httpHead(client, s"${server.baseUrl}/suites/css21/support/at-charset.css")
          ).foreach { resp =>
            resp.statusCode() should be(200)
            resp.headers().firstValue("Content-Type").orElse("") should be("text/css; charset=iso-8859-15")
            resp.headers().firstValue("Content-Length").orElse("") should be(cssBytes.length.toString)
            resp.headers().allValues("Link").asScala should be(Seq("<helper.css>; rel=stylesheet", "<other.css>; rel=preload"))
            resp.headers().firstValue("X-Dir-Scope").orElse("") should be("root")
            resp.headers().firstValue("Transfer-Encoding").isPresent should be(false)
          }

          // Symlinked sidecar pointing outside static root must be ignored
          val plainResp = httpGet(client, s"${server.baseUrl}/suites/css21/plain.txt")
          plainResp.statusCode() should be(200)
          plainResp.headers().firstValue("Content-Type").orElse("") should be("text/plain")
          plainResp.headers().firstValue("X-Leaked").isPresent should be(false)
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should list all available routes in HTML on GET / and HEAD /") {
      val tempDir = Files.createTempDirectory("grinder-http-routes-index-test")
      try {
        val suiteDir = tempDir.resolve("suite")
        val reportDir = tempDir.resolve("reports")
        Files.createDirectories(suiteDir)
        Files.createDirectories(reportDir)

        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir, filesDir = tempDir)) { (server, client) =>
          val resp = httpGet(client, s"${server.baseUrl}/")
          resp.statusCode() should be(200)
          resp.headers().firstValue("Content-Type").orElse("") should be("text/html; charset=utf-8")

          val html = new String(resp.body(), StandardCharsets.UTF_8)
          html should include("<!DOCTYPE html>")
          html should include("Grinder HTTP Server")
          html should include("""href="/api/suites"""")
          html should include("""href="/api/manifest.json"""")
          html should include("""href="/api/baselines"""")
          html should include("""href="/files/"""")
          html should include("/api/baselines/official/&lt;browser&gt;/results.json")
          html should include("/api/baselines/&lt;runId&gt;/results.json")
          html should include("/suites/css21/*")
          html should include("/reports/*")

          val headResp = httpHead(client, s"${server.baseUrl}/")
          headResp.statusCode() should be(200)
          headResp.headers().firstValue("Content-Type").orElse("") should be("text/html; charset=utf-8")
          headResp.headers().firstValue("Content-Length").orElse("") should be(resp.body().length.toString)
          headResp.body().length should be(0)
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should stop HTTP-Dispatcher and leave no live non-daemon threads after server.stop") {
      val tempDir = Files.createTempDirectory("grinder-http-stop-threads-test")
      try {
        val suiteDir = tempDir.resolve("suite")
        val reportDir = tempDir.resolve("reports")
        Files.createDirectories(suiteDir)
        Files.createDirectories(reportDir)

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir, filesDir = tempDir)) { (server, client) =>
          httpGet(client, s"${server.baseUrl}/api/suites").statusCode() should be(200)
        }

        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        def remainingNonDaemon: Set[Thread] =
          (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter(t => t.isAlive && !t.isDaemon)

        while (remainingNonDaemon.nonEmpty && System.nanoTime() < deadline) {
          Thread.sleep(20)
        }
        remainingNonDaemon should be(empty)
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should list /files directories in HTML sorted ascending by modification time and serve files with sidecar headers") {
      val tempDir = Files.createTempDirectory("grinder-http-files-route-test")
      try {
        val filesRoot = tempDir.resolve("pwd")
        val middleDir = filesRoot.resolve("middle-dir")
        val suiteDir = tempDir.resolve("suite")
        val reportDir = tempDir.resolve("reports")
        val outsideSecret = tempDir.resolve("secret.txt")
        Files.createDirectories(middleDir)
        Files.createDirectories(suiteDir)
        Files.createDirectories(reportDir)

        Files.writeString(outsideSecret, "outside-secret", StandardCharsets.UTF_8)

        // Create files whose alphabetical order ("alpha", "middle-dir", "zebra") differs from mtime order:
        // oldest: zebra.txt (T+10s), middle: middle-dir/ (T+20s), newest: alpha.html (T+30s)
        val oldestFile = filesRoot.resolve("zebra.txt")
        val newestFile = filesRoot.resolve("alpha.html")
        Files.writeString(oldestFile, "oldest", StandardCharsets.UTF_8)
        Files.writeString(newestFile, "<html>ok</html>", StandardCharsets.UTF_8)
        Files.writeString(filesRoot.resolve("__dir__.headers"), "X-Pwd-Root: yes\r\n", StandardCharsets.UTF_8)

        val cssBytes = "body { color: blue; }".getBytes(StandardCharsets.UTF_8)
        val subOldest = middleDir.resolve("z-old.css")
        val subNewest = middleDir.resolve("a-custom.css")
        Files.write(subOldest, cssBytes)
        Files.write(subNewest, cssBytes)
        val subHeaders = middleDir.resolve("a-custom.css.headers")
        Files.writeString(
          subHeaders,
          """Content-Type: text/css; charset=iso-8859-15
            |Link: <a.css>; rel=stylesheet
            |Link: <b.css>; rel=preload
            |Content-Length: 9999
            |Connection: close
            |""".stripMargin,
          StandardCharsets.UTF_8
        )
        Files.createSymbolicLink(filesRoot.resolve("outside-link.txt"), outsideSecret)

        val baseMs = 1700000000000L
        Files.setLastModifiedTime(filesRoot.resolve("__dir__.headers"), FileTime.fromMillis(baseMs + 5000L))
        Files.setLastModifiedTime(oldestFile, FileTime.fromMillis(baseMs + 10000L))
        Files.setLastModifiedTime(subOldest, FileTime.fromMillis(baseMs + 12000L))
        Files.setLastModifiedTime(subNewest, FileTime.fromMillis(baseMs + 15000L))
        Files.setLastModifiedTime(subHeaders, FileTime.fromMillis(baseMs + 18000L))
        Files.setLastModifiedTime(middleDir, FileTime.fromMillis(baseMs + 20000L))
        Files.setLastModifiedTime(newestFile, FileTime.fromMillis(baseMs + 30000L))

        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir, filesDir = filesRoot)) { (server, client) =>
          // Directory listing on /files and /files/ sorted ascending by modification time
          Seq(
            httpGet(client, s"${server.baseUrl}/files"),
            httpGet(client, s"${server.baseUrl}/files/")
          ).foreach { dirResp =>
            dirResp.statusCode() should be(200)
            dirResp.headers().firstValue("Content-Type").orElse("") should be("text/html; charset=utf-8")
            val body = new String(dirResp.body(), StandardCharsets.UTF_8)
            body should include("<!DOCTYPE html>")
            body should include("""href="/files/zebra.txt"""")
            body should include("""href="/files/middle-dir/"""")
            body should include("""href="/files/alpha.html"""")
            body should not include "outside-link.txt"

            val idxOldest = body.indexOf("""href="/files/zebra.txt"""")
            val idxMiddle = body.indexOf("""href="/files/middle-dir/"""")
            val idxNewest = body.indexOf("""href="/files/alpha.html"""")
            idxOldest should be < idxMiddle
            idxMiddle should be < idxNewest
          }

          val headDirResp = httpHead(client, s"${server.baseUrl}/files/")
          headDirResp.statusCode() should be(200)
          headDirResp.headers().firstValue("Content-Type").orElse("") should be("text/html; charset=utf-8")
          headDirResp.body().length should be(0)

          // Subdirectory listing with parent ../ link and ascending mtime order
          Seq(
            httpGet(client, s"${server.baseUrl}/files/middle-dir"),
            httpGet(client, s"${server.baseUrl}/files/middle-dir/")
          ).foreach { subResp =>
            subResp.statusCode() should be(200)
            subResp.headers().firstValue("Content-Type").orElse("") should be("text/html; charset=utf-8")
            val subBody = new String(subResp.body(), StandardCharsets.UTF_8)
            subBody should include("""href="/files/"><code>../</code></a>""")
            subBody.indexOf("""href="/files/middle-dir/z-old.css"""") should be <
              subBody.indexOf("""href="/files/middle-dir/a-custom.css"""")
          }

          // Regular files served with bare default MIME types and sidecar headers
          val htmlResp = httpGet(client, s"${server.baseUrl}/files/alpha.html")
          htmlResp.statusCode() should be(200)
          htmlResp.headers().firstValue("Content-Type").orElse("") should be("text/html")
          htmlResp.headers().firstValue("X-Pwd-Root").orElse("") should be("yes")
          new String(htmlResp.body(), StandardCharsets.UTF_8) should be("<html>ok</html>")

          val cssResp = httpGet(client, s"${server.baseUrl}/files/middle-dir/z-old.css")
          cssResp.statusCode() should be(200)
          cssResp.headers().firstValue("Content-Type").orElse("") should be("text/css")
          cssResp.headers().firstValue("X-Pwd-Root").orElse("") should be("yes")

          Seq(
            httpGet(client, s"${server.baseUrl}/files/middle-dir/a-custom.css"),
            httpHead(client, s"${server.baseUrl}/files/middle-dir/a-custom.css")
          ).foreach { resp =>
            resp.statusCode() should be(200)
            resp.headers().firstValue("Content-Type").orElse("") should be("text/css; charset=iso-8859-15")
            resp.headers().firstValue("Content-Length").orElse("") should be(cssBytes.length.toString)
            resp.headers().allValues("Link").asScala should be(Seq("<a.css>; rel=stylesheet", "<b.css>; rel=preload"))
            resp.headers().firstValue("X-Pwd-Root").orElse("") should be("yes")
          }

          // Security & non-listing routes remain strict
          httpGet(client, s"${server.baseUrl}/files/outside-link.txt").statusCode() should be(403)
          httpGet(client, s"${server.baseUrl}/files/%2e%2e/").statusCode() should be(403)
          httpGet(client, s"${server.baseUrl}/files/missing.txt").statusCode() should be(404)
          httpGet(client, s"${server.baseUrl}/suites/css21/").statusCode() should be(404)
          httpGet(client, s"${server.baseUrl}/reports/").statusCode() should be(404)
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should reject non-GET/HEAD methods, reject path traversal and outside symlinks, and reuse HTTP/1.1 keep-alive sockets") {
      val tempDir = Files.createTempDirectory("grinder-http-security-test")
      try {
        val suiteDir = tempDir.resolve("suite")
        val xhtmlDir = suiteDir.resolve("xhtml1")
        val reportDir = tempDir.resolve("reports")
        val outsideSecret = tempDir.resolve("secret.txt")
        Files.createDirectories(xhtmlDir)
        Files.createDirectories(reportDir)
        Files.writeString(outsideSecret, "top-secret", StandardCharsets.UTF_8)
        Files.writeString(xhtmlDir.resolve("ok.xht"), "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body/></html>", StandardCharsets.UTF_8)
        Files.writeString(xhtmlDir.resolve("two.css"), "body{}", StandardCharsets.UTF_8)
        Files.createSymbolicLink(xhtmlDir.resolve("escape-link.txt"), outsideSecret)

        withServer(ServeConfig(port = 0, suiteDir = suiteDir, reportDir = reportDir)) { (server, client) =>
          // Non-GET/HEAD rejected with 405
          Seq("POST", "PUT", "DELETE").foreach { m =>
            val resp = httpMethod(client, m, s"${server.baseUrl}/api/suites")
            resp.statusCode() should be(405)
            resp.headers().firstValue("Allow").orElse("") should be("GET, HEAD")
          }

          // Symlink escaping root rejected with 403
          httpGet(client, s"${server.baseUrl}/suites/css21/escape-link.txt").statusCode() should be(403)

          // Raw socket traversal checks + HTTP/1.1 keep-alive connection reuse
          val sock = new Socket()
          sock.connect(new InetSocketAddress(server.host, server.boundPort), 5000)
          sock.setSoTimeout(5000)
          try {
            val out = sock.getOutputStream
            val in = new BufferedInputStream(sock.getInputStream)

            // 1. Raw traversal with ..
            out.write(
              s"GET /suites/css21/../../secret.txt HTTP/1.1\r\nHost: ${server.host}\r\nConnection: keep-alive\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII)
            )
            out.flush()
            val (s1, _, b1) = readHttpResponseOnSocket(in)
            s1 should be(403)
            new String(b1, StandardCharsets.UTF_8) should not include "top-secret"

            // 2. Percent-encoded traversal %2e%2e on the same socket
            out.write(
              s"GET /suites/css21/%2e%2e/secret.txt HTTP/1.1\r\nHost: ${server.host}\r\nConnection: keep-alive\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII)
            )
            out.flush()
            val (s2, _, _) = readHttpResponseOnSocket(in)
            s2 should be(403)

            // 3. Valid API request on the same socket
            out.write(
              s"GET /api/suites HTTP/1.1\r\nHost: ${server.host}\r\nConnection: keep-alive\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII)
            )
            out.flush()
            val (s3, h3, b3) = readHttpResponseOnSocket(in)
            s3 should be(200)
            h3.get("connection").map(_.toLowerCase) should not be Some("close")
            new String(b3, StandardCharsets.UTF_8) should include("css21")

            // 4. Valid static file request on the same socket
            out.write(
              s"GET /suites/css21/two.css HTTP/1.1\r\nHost: ${server.host}\r\nConnection: close\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII)
            )
            out.flush()
            val (s4, _, b4) = readHttpResponseOnSocket(in)
            s4 should be(200)
            new String(b4, StandardCharsets.UTF_8) should be("body{}")
          } finally {
            sock.close()
          }
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }
  }

  describe("ServeConfig & serve CLI help") {

    it("should parse valid serve options and reject invalid --port, --threads, --host, or missing --testCases") {
      val tempDir = Files.createTempDirectory("grinder-serve-config-test")
      try {
        val suiteDir = tempDir.resolve("my-suite")
        val reportDir = tempDir.resolve("my-reports")
        val casesFile = tempDir.resolve("cases.xml")
        Files.createDirectories(suiteDir)
        Files.createDirectories(reportDir)
        Files.writeString(casesFile, "<tests/>", StandardCharsets.UTF_8)

        val cfg = ServeConfig.fromOptions(
          Map(
            "host" -> "0.0.0.0",
            "port" -> "0",
            "suite-dir" -> suiteDir.toString,
            "report-dir" -> reportDir.toString,
            "baseline-dir" -> tempDir.resolve("nonexistent-baselines").toString,
            "test-cases" -> casesFile.toString,
            "threads" -> "6"
          )
        )
        cfg.host should be("0.0.0.0")
        cfg.port should be(0)
        cfg.suiteDir should be(suiteDir.toAbsolutePath.normalize())
        cfg.reportDir should be(reportDir.toAbsolutePath.normalize())
        cfg.baselineDir should be(tempDir.resolve("nonexistent-baselines").toAbsolutePath.normalize())
        cfg.testCasesFile should be(Some(casesFile.toAbsolutePath.normalize()))
        cfg.threads should be(6)

        val defaultCfg = ServeConfig.fromOptions(Map.empty)
        defaultCfg.baselineDir should be(java.nio.file.Paths.get(Boot.UserDir, "grinderBaselines").toAbsolutePath.normalize())
        defaultCfg.filesDir should be(java.nio.file.Paths.get(Boot.UserDir).toAbsolutePath.normalize())

        intercept[InvalidConfigurationException] {
          ServeConfig.fromOptions(Map("baselineDir" -> "   "))
        }

        intercept[InvalidConfigurationException] {
          ServeConfig.fromOptions(Map("port" -> "70000"))
        }
        intercept[InvalidConfigurationException] {
          ServeConfig.fromOptions(Map("port" -> "abc"))
        }
        intercept[InvalidConfigurationException] {
          ServeConfig.fromOptions(Map("threads" -> "0"))
        }
        intercept[InvalidConfigurationException] {
          ServeConfig.fromOptions(Map("host" -> "   "))
        }
        intercept[InvalidConfigurationException] {
          ServeConfig.fromOptions(Map("testCases" -> tempDir.resolve("missing.xml").toString))
        }
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should list serve in Boot.printHelp and print serve usage on --help") {
      def captureStdout(block: => Unit): String = {
        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        try {
          scala.Console.withOut(outStream) {
            block
          }
        } finally {
          outStream.close()
        }
        outBytes.toString("UTF-8")
      }

      val topHelp = captureStdout(Boot.printHelp())
      topHelp should include("serve")
      topHelp should include("--port=3010")

      val serveHelp = captureStdout(Boot.main(Array("serve", "--help")))
      serveHelp should include("Usage: serve")
      serveHelp should include("--suiteDir")
      serveHelp should include("--reportDir")
      serveHelp should include("--baselineDir")
      serveHelp should include("--testCases")
    }
  }
}
