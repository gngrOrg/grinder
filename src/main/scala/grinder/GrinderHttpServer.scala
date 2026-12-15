package grinder

import com.google.gson.{GsonBuilder, JsonArray, JsonNull, JsonObject, JsonParser, JsonPrimitive}
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import java.io.IOException
import java.net.{InetSocketAddress, URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.{Instant, LocalDateTime, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.{ConcurrentHashMap, Executors, ExecutorService, ThreadFactory}
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

sealed trait ManifestSourceKind
object ManifestSourceKind {
  case object ReftestToc extends ManifestSourceKind
  case object TestCasesXml extends ManifestSourceKind
}

case class ServeConfig(
  host: String = ServeConfig.DefaultHost,
  port: Int = ServeConfig.DefaultPort,
  suiteDir: Path = Paths.get(Boot.UserDir, "nightly-unstable").normalize(),
  reportDir: Path = Paths.get(Boot.UserDir, ReportConfig.DefaultDirName).normalize(),
  baselineDir: Path = Paths.get(Boot.UserDir, ServeConfig.DefaultBaselineDirName).normalize(),
  filesDir: Path = Paths.get(Boot.UserDir).toAbsolutePath.normalize(),
  testCasesFile: Option[Path] = None,
  threads: Int = ServeConfig.DefaultThreads
) {

  def resolvedSuiteStaticRoot: Path = {
    val xhtmlDir = suiteDir.resolve("xhtml1")
    if (Files.isDirectory(xhtmlDir)) xhtmlDir.normalize() else suiteDir.normalize()
  }

  def resolveManifestSource(): Option[(ManifestSourceKind, Path)] = {
    testCasesFile match {
      case Some(explicitPath) =>
        if (Files.isRegularFile(explicitPath)) Some((ManifestSourceKind.TestCasesXml, explicitPath))
        else None
      case None =>
        val tocRoot = suiteDir.resolve("reftest-toc.xht")
        if (Files.isRegularFile(tocRoot)) {
          Some((ManifestSourceKind.ReftestToc, tocRoot.normalize()))
        } else {
          val tocXhtml = suiteDir.resolve("xhtml1").resolve("reftest-toc.xht")
          if (Files.isRegularFile(tocXhtml)) {
            Some((ManifestSourceKind.ReftestToc, tocXhtml.normalize()))
          } else {
            val defaultCases = Paths.get(Boot.UserDir, "data", "test-cases.xml")
            if (Files.isRegularFile(defaultCases)) {
              Some((ManifestSourceKind.TestCasesXml, defaultCases.normalize()))
            } else {
              None
            }
          }
        }
    }
  }
}

object ServeConfig {
  val DefaultHost: String = "127.0.0.1"
  val DefaultPort: Int = 3010
  val DefaultBaselineDirName: String = "grinderBaselines"
  val DefaultThreads: Int = math.max(4, math.min(16, Runtime.getRuntime.availableProcessors() * 2))

  private[grinder] def resolveUserPath(rawPath: String): Path = {
    val trimmed = rawPath.trim
    if (trimmed.startsWith("~/")) {
      Paths.get(System.getProperty("user.home"), trimmed.substring(2)).toAbsolutePath.normalize()
    } else if (trimmed == "~") {
      Paths.get(System.getProperty("user.home")).toAbsolutePath.normalize()
    } else {
      val p = Paths.get(trimmed)
      if (p.isAbsolute) p.normalize()
      else Paths.get(Boot.UserDir, trimmed).toAbsolutePath.normalize()
    }
  }

  def fromOptions(options: Map[String, String]): ServeConfig = {
    val host = options.get("host") match {
      case None => DefaultHost
      case Some(raw) =>
        val trimmed = raw.trim
        if (trimmed.isEmpty) {
          throw new InvalidConfigurationException(s"Invalid --host value: '$raw'. Expected a non-empty host.")
        }
        trimmed
    }

    val port = options.get("port") match {
      case None => DefaultPort
      case Some(raw) =>
        val trimmed = raw.trim
        scala.util.Try(trimmed.toInt).toOption match {
          case Some(p) if p >= 0 && p <= 65535 => p
          case _ =>
            throw new InvalidConfigurationException(
              s"Invalid --port value: '$raw'. Expected an integer in 0..65535."
            )
        }
    }

    val suiteDir = options.get("suiteDir")
      .orElse(options.get("suite-dir"))
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(resolveUserPath)
      .getOrElse(Paths.get(Boot.UserDir, "nightly-unstable").toAbsolutePath.normalize())

    val reportDir = ReportConfig.resolveReportBaseDir(options).toAbsolutePath.normalize()

    val baselineDir = options.get("baselineDir")
      .orElse(options.get("baseline-dir")) match {
      case None =>
        Paths.get(Boot.UserDir, DefaultBaselineDirName).toAbsolutePath.normalize()
      case Some(raw) =>
        val trimmed = raw.trim
        if (trimmed.isEmpty) {
          throw new InvalidConfigurationException(
            s"Invalid --baselineDir value: '$raw'. Expected a directory path."
          )
        }
        resolveUserPath(trimmed)
    }

    val testCasesFile = options.get("testCases")
      .orElse(options.get("test-cases")) match {
      case None => None
      case Some(raw) =>
        val trimmed = raw.trim
        if (trimmed.isEmpty) {
          throw new InvalidConfigurationException(s"Invalid --testCases value: '$raw'. Expected a file path.")
        }
        val resolved = resolveUserPath(trimmed)
        if (!Files.isRegularFile(resolved)) {
          throw new InvalidConfigurationException(
            s"Test cases file not found: $resolved"
          )
        }
        Some(resolved)
    }

    val threads = options.get("threads") match {
      case None => DefaultThreads
      case Some(raw) =>
        val trimmed = raw.trim
        scala.util.Try(trimmed.toInt).toOption match {
          case Some(t) if t > 0 => t
          case _ =>
            throw new InvalidConfigurationException(
              s"Invalid --threads value: '$raw'. Expected a positive integer."
            )
        }
    }

    val filesDir = Paths.get(Boot.UserDir).toAbsolutePath.normalize()

    ServeConfig(
      host = host,
      port = port,
      suiteDir = suiteDir,
      reportDir = reportDir,
      baselineDir = baselineDir,
      filesDir = filesDir,
      testCasesFile = testCasesFile,
      threads = threads
    )
  }
}

object GrinderHttpServer {
  val SuiteIdCss21: String = "css21"
  val SuiteNameCss21: String = "CSS 2.1 / CSS Reftests"

  private val JsonContentType = "application/json; charset=utf-8"
  private val HtmlContentType = "text/html; charset=utf-8"
  private val RunIdTimestampRegex = """^(\d{4})(\d{2})(\d{2})-(\d{2})(\d{2})(\d{2})(?:_\d+)?$""".r

  val AvailableRoutes: Seq[(String, String)] = Seq(
    "/" -> "List all available routes",
    "/api/suites" -> "List available test suites",
    "/api/suites/css21/manifest.json" -> "CSS 2.1 reftest manifest and CI parity settings",
    "/api/manifest.json" -> "Alias for /api/suites/css21/manifest.json",
    "/api/baselines" -> "List official and archived baselines (optional ?browser=<name>)",
    "/api/baselines/official/<browser>/results.json" -> "Checked-in official baseline for <browser>",
    "/api/baselines/official/results.json" -> "Official baseline alias (optional ?browser=<name>)",
    "/api/baselines/latest/results.json" -> "Latest archived baseline (optional ?browser=<name>)",
    "/api/baselines/<runId>/results.json" -> "Archived baseline for <runId>",
    "/suites/css21/*" -> "Static CSS 2.1 suite files",
    "/reports/*" -> "Static files from the report directory",
    "/files/" -> "Browse and serve static files from the server working directory"
  )

  private final case class DirectoryEntry(
    name: String,
    isDirectory: Boolean,
    lastModifiedMs: Long,
    size: Long
  )

  private def escapeHtml(s: String): String = {
    val sb = new StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
      s.charAt(i) match {
        case '&'  => sb.append("&amp;")
        case '<'  => sb.append("&lt;")
        case '>'  => sb.append("&gt;")
        case '"'  => sb.append("&quot;")
        case '\'' => sb.append("&#39;")
        case c    => sb.append(c)
      }
      i += 1
    }
    sb.toString()
  }

  private def encodePathSegments(segments: Seq[String]): String = {
    segments.map { seg =>
      URLEncoder.encode(seg, StandardCharsets.UTF_8.name()).replace("+", "%20")
    }.mkString("/")
  }

  private final case class ManifestCacheKey(path: Path, lastModifiedMs: Long, fileSize: Long)
  private final case class CachedManifest(key: ManifestCacheKey, bytes: Array[Byte])

  private final case class BaselineSummary(
    runId: String,
    timestamp: String,
    sortEpochSeconds: Long,
    browser: String,
    passCount: Int,
    totalCount: Int,
    projectedResultsBytes: Array[Byte]
  )

  private final case class OfficialBaselineSummary(
    browser: String,
    timestamp: String,
    passCount: Int,
    totalCount: Int,
    projectedResultsBytes: Array[Byte]
  )

  private final case class CachedEntry[A](
    lastModifiedMs: Long,
    fileSize: Long,
    value: A
  )

  private final case class ParsedResultsJson(
    metaObj: JsonObject,
    passCount: Int,
    totalCount: Int,
    resultsMapObj: JsonObject
  )

  private val MimeTypesByExt: Map[String, String] = Map(
    ".xht" -> "application/xhtml+xml",
    ".xhtml" -> "application/xhtml+xml",
    ".html" -> "text/html",
    ".htm" -> "text/html",
    ".css" -> "text/css",
    ".js" -> "application/javascript",
    ".mjs" -> "application/javascript",
    ".json" -> "application/json",
    ".xml" -> "application/xml",
    ".txt" -> "text/plain",
    ".png" -> "image/png",
    ".gif" -> "image/gif",
    ".jpg" -> "image/jpeg",
    ".jpeg" -> "image/jpeg",
    ".svg" -> "image/svg+xml",
    ".webp" -> "image/webp",
    ".ico" -> "image/x-icon",
    ".woff" -> "font/woff",
    ".woff2" -> "font/woff2",
    ".ttf" -> "font/ttf",
    ".otf" -> "font/otf"
  )

  private val DisallowedSidecarHeaders: Set[String] = Set(
    "content-length",
    "transfer-encoding",
    "connection",
    "keep-alive",
    "upgrade",
    "te",
    "trailer"
  )

  private[grinder] def loadSidecarHeaders(rootReal: Path, fileReal: Path): Seq[(String, String)] = {
    val fileNameLower = fileReal.getFileName.toString.toLowerCase(Locale.ROOT)
    if (fileNameLower.endsWith(".headers")) {
      Seq.empty
    } else {
      val dirsBottomUp = scala.collection.mutable.ArrayBuffer.empty[Path]
      var cur = fileReal.getParent
      while (cur != null && cur.startsWith(rootReal)) {
        dirsBottomUp += cur
        cur = if (cur == rootReal) null else cur.getParent
      }

      val candidates = dirsBottomUp.reverse.map(_.resolve("__dir__.headers")).toVector :+
        fileReal.resolveSibling(fileReal.getFileName.toString + ".headers")

      val parsed = Vector.newBuilder[(String, String)]
      candidates.foreach { sidecar =>
        try {
          if (Files.isRegularFile(sidecar)) {
            val sidecarReal = sidecar.toRealPath()
            if (sidecarReal.startsWith(rootReal)) {
              val raw = new String(Files.readAllBytes(sidecarReal), StandardCharsets.ISO_8859_1)
              raw.split("\r?\n").foreach { line =>
                val trimmed = line.trim
                if (trimmed.nonEmpty) {
                  val colonIdx = trimmed.indexOf(':')
                  if (colonIdx > 0) {
                    val name = trimmed.substring(0, colonIdx).trim
                    val value = trimmed.substring(colonIdx + 1).trim
                    val isSafe =
                      name.nonEmpty &&
                      !name.contains('\r') &&
                      !name.contains('\n') &&
                      !value.contains('\r') &&
                      !value.contains('\n') &&
                      !DisallowedSidecarHeaders.contains(name.toLowerCase(Locale.ROOT))
                    if (isSafe) {
                      parsed += (name -> value)
                    }
                  }
                }
              }
            }
          }
        } catch {
          case NonFatal(_) =>
        }
      }
      parsed.result()
    }
  }

  private[grinder] def contentTypeForPath(path: Path): String = {
    val fileName = path.getFileName.toString.toLowerCase(Locale.ROOT)
    val dotIdx = fileName.lastIndexOf('.')
    if (dotIdx >= 0) {
      MimeTypesByExt.getOrElse(fileName.substring(dotIdx), "application/octet-stream")
    } else {
      "application/octet-stream"
    }
  }

  private def hasDotDotSegment(path: String): Boolean = {
    path.split('/').exists(_ == "..")
  }

  private def isUnsafeRawSegment(raw: String): Boolean = {
    val lower = raw.toLowerCase(Locale.ROOT)
    raw.contains('\\') ||
    raw.contains('\u0000') ||
    lower.contains("%2e%2e") ||
    lower.contains("%2f") ||
    lower.contains("%5c") ||
    lower.contains("%00") ||
    hasDotDotSegment(raw)
  }

  private def parseTimestamp(runId: String, metaObj: JsonObject, lastModifiedMs: Long): (String, Long) = {
    runId match {
      case RunIdTimestampRegex(y, m, d, hh, mm, ss) =>
        try {
          val ldt = LocalDateTime.of(y.toInt, m.toInt, d.toInt, hh.toInt, mm.toInt, ss.toInt)
          val instant = ldt.toInstant(ZoneOffset.UTC)
          (DateTimeFormatter.ISO_INSTANT.format(instant), instant.getEpochSecond)
        } catch {
          case NonFatal(_) => fallbackTimestamp(metaObj, lastModifiedMs)
        }
      case _ =>
        fallbackTimestamp(metaObj, lastModifiedMs)
    }
  }

  private def fallbackTimestamp(metaObj: JsonObject, lastModifiedMs: Long): (String, Long) = {
    val startDateOpt = if (metaObj != null && metaObj.has("startDate") && metaObj.get("startDate").isJsonPrimitive) {
      scala.util.Try {
        val dateStr = metaObj.get("startDate").getAsString.trim
        val parts = dateStr.split('-')
        val ldt = LocalDateTime.of(parts(0).toInt, parts(1).toInt, parts(2).toInt, 0, 0, 0)
        val instant = ldt.toInstant(ZoneOffset.UTC)
        (DateTimeFormatter.ISO_INSTANT.format(instant), instant.getEpochSecond)
      }.toOption
    } else None

    startDateOpt.getOrElse {
      val instant = Instant.ofEpochMilli(lastModifiedMs).truncatedTo(ChronoUnit.SECONDS)
      (DateTimeFormatter.ISO_INSTANT.format(instant), instant.getEpochSecond)
    }
  }

  private def parseOfficialTimestamp(metaObj: JsonObject, lastModifiedMs: Long): String = {
    val fromMeta = if (metaObj != null && metaObj.has("startDate") && metaObj.get("startDate").isJsonPrimitive) {
      val s = metaObj.get("startDate").getAsString.trim
      if (s.nonEmpty) Some(s) else None
    } else None

    fromMeta.getOrElse {
      DateTimeFormatter.ISO_LOCAL_DATE.format(
        Instant.ofEpochMilli(lastModifiedMs).atZone(ZoneOffset.UTC).toLocalDate
      )
    }
  }
}

class GrinderHttpServer(val config: ServeConfig) {
  import GrinderHttpServer._

  private val gson = new GsonBuilder().setPrettyPrinting().create()
  private val gsonWithNulls = new GsonBuilder().serializeNulls().setPrettyPrinting().create()

  private val manifestLock = new AnyRef
  @volatile private var manifestCache: Option[CachedManifest] = None

  private val baselineCache = new ConcurrentHashMap[String, CachedEntry[BaselineSummary]]()
  private val officialBaselineCache = new ConcurrentHashMap[String, CachedEntry[OfficialBaselineSummary]]()

  private val threadCounter = new AtomicInteger(1)
  private val executor: ExecutorService = Executors.newFixedThreadPool(
    config.threads,
    new ThreadFactory {
      override def newThread(r: Runnable): Thread = {
        val t = new Thread(r, s"grinder-http-${threadCounter.getAndIncrement()}")
        t.setDaemon(true)
        t
      }
    }
  )

  private val server: HttpServer = {
    val srv = HttpServer.create(new InetSocketAddress(config.host, config.port), 0)
    srv.setExecutor(executor)
    srv.createContext("/", new RootHandler())
    srv
  }

  def start(): Unit = server.start()

  def stop(delaySeconds: Int = 0): Unit = {
    server.stop(delaySeconds)
    executor.shutdownNow()
  }

  def host: String = config.host

  def boundPort: Int = server.getAddress.getPort

  def baseUrl: String = s"http://$host:$boundPort"

  private final class RootHandler extends HttpHandler {
    override def handle(exchange: HttpExchange): Unit = {
      try {
        val method = exchange.getRequestMethod.toUpperCase(Locale.ROOT)
        if (method != "GET" && method != "HEAD") {
          drainRequestBody(exchange)
          exchange.getResponseHeaders.set("Allow", "GET, HEAD")
          sendJsonError(exchange, 405, s"Method not allowed: $method", isHead = false)
        } else {
          drainRequestBody(exchange)
          val isHead = method == "HEAD"
          val rawPath = Option(exchange.getRequestURI.getRawPath).getOrElse("/")
          dispatch(exchange, rawPath, isHead)
        }
      } catch {
        case NonFatal(e) =>
          try {
            sendJsonError(exchange, 500, s"Internal server error: ${e.getMessage}", isHead = false)
          } catch {
            case NonFatal(_) =>
          }
      } finally {
        exchange.close()
      }
    }
  }

  private def dispatch(exchange: HttpExchange, rawPath: String, isHead: Boolean): Unit = {
    if (rawPath == "/") {
      handleIndex(exchange, isHead)
    } else if (rawPath == "/api/suites") {
      handleSuites(exchange, isHead)
    } else if (rawPath == "/api/manifest.json") {
      handleManifest(exchange, SuiteIdCss21, isHead)
    } else if (rawPath.startsWith("/api/suites/") && rawPath.endsWith("/manifest.json")) {
      val suiteId = rawPath.stripPrefix("/api/suites/").stripSuffix("/manifest.json")
      if (suiteId == SuiteIdCss21) {
        handleManifest(exchange, suiteId, isHead)
      } else {
        sendJsonError(exchange, 404, s"Unknown suite: $suiteId", isHead)
      }
    } else if (rawPath == "/api/baselines") {
      handleBaselinesList(exchange, isHead)
    } else if (rawPath == "/api/baselines/official/results.json") {
      handleOfficialAliasResults(exchange, isHead)
    } else if (rawPath.startsWith("/api/baselines/official/") && rawPath.endsWith("/results.json")) {
      val browserRaw = rawPath.stripPrefix("/api/baselines/official/").stripSuffix("/results.json")
      handleOfficialBrowserResults(exchange, browserRaw, isHead)
    } else if (rawPath.startsWith("/api/baselines/") && rawPath.endsWith("/results.json")) {
      val runIdRaw = rawPath.stripPrefix("/api/baselines/").stripSuffix("/results.json")
      handleBaselineResults(exchange, runIdRaw, isHead)
    } else if (rawPath.startsWith("/suites/css21/")) {
      val rel = rawPath.stripPrefix("/suites/css21/")
      handleStaticFile(exchange, config.resolvedSuiteStaticRoot, rel, isHead)
    } else if (rawPath.startsWith("/reports/")) {
      val rel = rawPath.stripPrefix("/reports/")
      handleStaticFile(exchange, config.reportDir, rel, isHead)
    } else if (rawPath == "/files") {
      handleStaticFile(exchange, config.filesDir, "", isHead, allowDirectoryListing = true, mountPrefix = "/files")
    } else if (rawPath.startsWith("/files/")) {
      val rel = rawPath.stripPrefix("/files/")
      handleStaticFile(exchange, config.filesDir, rel, isHead, allowDirectoryListing = true, mountPrefix = "/files")
    } else {
      sendJsonError(exchange, 404, s"Not found: $rawPath", isHead)
    }
  }

  private def handleIndex(exchange: HttpExchange, isHead: Boolean): Unit = {
    val rows = AvailableRoutes.map { case (path, description) =>
      val escapedPath = escapeHtml(path)
      val pathCell = if (path.contains('<') || path.contains('*')) {
        s"<code>$escapedPath</code>"
      } else {
        s"""<a href="$escapedPath"><code>$escapedPath</code></a>"""
      }
      s"""<tr><td><code>GET, HEAD</code></td><td>$pathCell</td><td>${escapeHtml(description)}</td></tr>"""
    }.mkString("\n      ")

    val html =
      s"""<!DOCTYPE html>
         |<html lang="en">
         |<head>
         |  <meta charset="utf-8" />
         |  <title>Grinder HTTP Server</title>
         |  <style>
         |    body { font-family: system-ui, -apple-system, sans-serif; margin: 2rem; line-height: 1.5; }
         |    table { border-collapse: collapse; width: 100%; max-width: 960px; }
         |    th, td { border: 1px solid #d0d7de; padding: 0.5rem 0.75rem; text-align: left; }
         |    th { background: #f6f8fa; }
         |    code { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
         |  </style>
         |</head>
         |<body>
         |  <h1>Grinder HTTP Server</h1>
         |  <table>
         |    <thead>
         |      <tr><th>Methods</th><th>Route</th><th>Description</th></tr>
         |    </thead>
         |    <tbody>
         |      $rows
         |    </tbody>
         |  </table>
         |</body>
         |</html>
         |""".stripMargin

    val bytes = html.getBytes(StandardCharsets.UTF_8)
    sendBytes(exchange, 200, HtmlContentType, bytes, isHead)
  }

  private def handleSuites(exchange: HttpExchange, isHead: Boolean): Unit = {
    val root = new JsonObject()
    val suitesArr = new JsonArray()
    val css21 = new JsonObject()
    css21.addProperty("id", SuiteIdCss21)
    css21.addProperty("name", SuiteNameCss21)
    css21.addProperty("manifestUrl", s"/api/suites/$SuiteIdCss21/manifest.json")
    suitesArr.add(css21)
    root.add("suites", suitesArr)

    val bytes = gson.toJson(root).getBytes(StandardCharsets.UTF_8)
    sendBytes(exchange, 200, JsonContentType, bytes, isHead)
  }

  private def handleManifest(exchange: HttpExchange, suiteId: String, isHead: Boolean): Unit = {
    config.resolveManifestSource() match {
      case None =>
        sendJsonError(exchange, 404, "Manifest source not found", isHead)
      case Some((kind, sourcePath)) =>
        val normalized = sourcePath.toAbsolutePath.normalize()
        val key = ManifestCacheKey(
          normalized,
          Files.getLastModifiedTime(normalized).toMillis,
          Files.size(normalized)
        )
        val cachedOpt = manifestCache.filter(_.key == key)
        val bytes = cachedOpt match {
          case Some(cached) => cached.bytes
          case None =>
            manifestLock.synchronized {
              manifestCache.filter(_.key == key) match {
                case Some(cached) => cached.bytes
                case None =>
                  val generated = buildManifestBytes(suiteId, kind, normalized)
                  manifestCache = Some(CachedManifest(key, generated))
                  generated
              }
            }
        }
        sendBytes(exchange, 200, JsonContentType, bytes, isHead)
    }
  }

  private def buildManifestBytes(suiteId: String, kind: ManifestSourceKind, sourcePath: Path): Array[Byte] = {
    val testCases: Seq[TestCase] = kind match {
      case ManifestSourceKind.ReftestToc   => new CssReftestXmlParser().parseTestCases(sourcePath.toFile)
      case ManifestSourceKind.TestCasesXml => new TestXmlParser().parseFile(sourcePath.toFile)
    }

    val defaultViewport = new JsonObject()
    defaultViewport.addProperty("width", Integer.valueOf(Grinder.DefaultViewportWidth))
    defaultViewport.addProperty("height", Integer.valueOf(Grinder.DefaultViewportHeight))

    val comparison = new JsonObject()
    comparison.addProperty("mode", "grinder-fuzzy")
    comparison.addProperty("channelThreshold", Integer.valueOf(GrinderUtil.ComparisonThreshold))
    comparison.addProperty("failureThreshold", Integer.valueOf(GrinderUtil.FailureThreshold))
    comparison.addProperty("failureScale", java.lang.Double.valueOf(1.0d))

    val testsArr = new JsonArray()
    testCases.foreach { tc =>
      val testObj = new JsonObject()
      testObj.addProperty("id", tc.testHref)
      testObj.addProperty("testPath", tc.testHref)

      val refsArr = new JsonArray()
      val refObj = new JsonObject()
      refObj.addProperty("path", tc.referenceHref)
      refObj.addProperty("relation", "match")
      refsArr.add(refObj)
      testObj.add("refs", refsArr)

      val flagsArr = new JsonArray()
      tc.flags.foreach(f => flagsArr.add(new JsonPrimitive(f)))
      testObj.add("flags", flagsArr)

      testObj.add("tags", new JsonArray())
      testsArr.add(testObj)
    }

    val root = new JsonObject()
    root.addProperty("schemaVersion", Integer.valueOf(1))
    root.addProperty("suite", suiteId)
    root.addProperty("baseUrl", s"/suites/$suiteId/")
    root.add("defaultViewport", defaultViewport)
    root.addProperty("dpi", Integer.valueOf(Grinder.DefaultDpi))
    root.add("comparison", comparison)
    root.add("tests", testsArr)

    gson.toJson(root).getBytes(StandardCharsets.UTF_8)
  }

  private def handleBaselinesList(exchange: HttpExchange, isHead: Boolean): Unit = {
    val browserFilterOpt = extractQueryParam(exchange.getRequestURI.getRawQuery, "browser")
    val official = scanOfficialBaselines(browserFilterOpt)
    val filtered = scanBaselines(browserFilterOpt)

    val root = new JsonObject()
    filtered.headOption match {
      case Some(latest) => root.addProperty("latest", latest.runId)
      case None         => root.add("latest", JsonNull.INSTANCE)
    }

    val officialArr = new JsonArray()
    official.foreach { o =>
      val obj = new JsonObject()
      obj.addProperty("browser", o.browser)
      obj.addProperty("timestamp", o.timestamp)
      obj.addProperty("passCount", Integer.valueOf(o.passCount))
      obj.addProperty("totalCount", Integer.valueOf(o.totalCount))
      obj.addProperty("resultsUrl", s"/api/baselines/official/${o.browser}/results.json")
      officialArr.add(obj)
    }
    root.add("official", officialArr)

    val arr = new JsonArray()
    filtered.foreach { b =>
      val obj = new JsonObject()
      obj.addProperty("runId", b.runId)
      obj.addProperty("timestamp", b.timestamp)
      obj.addProperty("browser", b.browser)
      obj.addProperty("passCount", Integer.valueOf(b.passCount))
      obj.addProperty("totalCount", Integer.valueOf(b.totalCount))
      obj.addProperty("resultsUrl", s"/api/baselines/${b.runId}/results.json")
      arr.add(obj)
    }
    root.add("baselines", arr)

    val bytes = gsonWithNulls.toJson(root).getBytes(StandardCharsets.UTF_8)
    sendBytes(exchange, 200, JsonContentType, bytes, isHead)
  }

  private def validateSinglePathSegment(raw: String, label: String): Either[(Int, String), String] = {
    if (raw.isEmpty) {
      Left((404, s"Missing $label"))
    } else if (isUnsafeRawSegment(raw)) {
      Left((403, s"Invalid $label"))
    } else {
      decodeSegment(raw) match {
        case Left(msg) =>
          Left((400, msg))
        case Right(decoded) =>
          if (decoded.isEmpty) {
            Left((404, s"Missing $label"))
          } else if (decoded.contains('/') || decoded.contains('\\') || decoded.contains("..") || decoded.contains('\u0000')) {
            Left((403, s"Invalid $label"))
          } else {
            Right(decoded)
          }
      }
    }
  }

  private def handleOfficialBrowserResults(exchange: HttpExchange, browserRaw: String, isHead: Boolean): Unit = {
    validateSinglePathSegment(browserRaw, "browser") match {
      case Left((status, msg)) =>
        sendJsonError(exchange, status, msg, isHead)
      case Right(browser) =>
        scanOfficialBaselines(None).find(_.browser.equalsIgnoreCase(browser)) match {
          case Some(summary) =>
            sendBytes(exchange, 200, JsonContentType, summary.projectedResultsBytes, isHead)
          case None =>
            sendJsonError(exchange, 404, s"Official baseline not found: $browser", isHead)
        }
    }
  }

  private def handleOfficialAliasResults(exchange: HttpExchange, isHead: Boolean): Unit = {
    val browserFilterOpt = extractQueryParam(exchange.getRequestURI.getRawQuery, "browser")
    browserFilterOpt match {
      case Some(browser) =>
        scanOfficialBaselines(None).find(_.browser.equalsIgnoreCase(browser)) match {
          case Some(summary) =>
            sendBytes(exchange, 200, JsonContentType, summary.projectedResultsBytes, isHead)
          case None =>
            sendJsonError(exchange, 404, s"Official baseline not found: $browser", isHead)
        }
      case None =>
        val all = scanOfficialBaselines(None)
        if (all.isEmpty) {
          sendJsonError(exchange, 404, "No official baselines available", isHead)
        } else if (all.size == 1) {
          sendBytes(exchange, 200, JsonContentType, all.head.projectedResultsBytes, isHead)
        } else {
          val names = all.map(_.browser).mkString(", ")
          sendJsonError(exchange, 400, s"Multiple official baselines available ($names); specify ?browser=<name>", isHead)
        }
    }
  }

  private def handleBaselineResults(exchange: HttpExchange, runIdRaw: String, isHead: Boolean): Unit = {
    validateSinglePathSegment(runIdRaw, "baseline runId") match {
      case Left((status, msg)) =>
        sendJsonError(exchange, status, msg, isHead)
      case Right(runId) =>
        val browserFilterOpt = if (runId == "latest") extractQueryParam(exchange.getRequestURI.getRawQuery, "browser") else None
        val baselines = scanBaselines(browserFilterOpt)
        val matchedOpt = if (runId == "latest") baselines.headOption else baselines.find(_.runId == runId)
        matchedOpt match {
          case Some(summary) =>
            sendBytes(exchange, 200, JsonContentType, summary.projectedResultsBytes, isHead)
          case None =>
            sendJsonError(exchange, 404, s"Baseline not found: $runId", isHead)
        }
    }
  }

  private def scanResultsDirectories[A](
    rootDir: Path,
    cache: ConcurrentHashMap[String, CachedEntry[A]]
  )(parseFn: (String, Path, Long, Long) => Option[A]): Vector[A] = {
    if (!Files.isDirectory(rootDir)) {
      cache.clear()
      Vector.empty
    } else {
      val activeKeys = scala.collection.mutable.HashSet.empty[String]
      val collected = Vector.newBuilder[A]

      val stream = Files.list(rootDir)
      try {
        val dirs = stream.iterator().asScala.filter(Files.isDirectory(_)).toList
        dirs.foreach { dir =>
          val key = dir.getFileName.toString
          val resultsFile = dir.resolve("results.json")
          if (Files.isRegularFile(resultsFile)) {
            activeKeys += key
            try {
              val lastModifiedMs = Files.getLastModifiedTime(resultsFile).toMillis
              val fileSize = Files.size(resultsFile)
              val existing = cache.get(key)
              val entryOpt = if (existing != null && existing.lastModifiedMs == lastModifiedMs && existing.fileSize == fileSize) {
                Some(existing.value)
              } else {
                parseFn(key, resultsFile, lastModifiedMs, fileSize).map { parsed =>
                  cache.put(key, CachedEntry(lastModifiedMs, fileSize, parsed))
                  parsed
                }
              }
              entryOpt.foreach(collected += _)
            } catch {
              case NonFatal(_) =>
            }
          }
        }
      } finally {
        stream.close()
      }

      cache.keySet().asScala.toList.foreach { key =>
        if (!activeKeys.contains(key)) {
          cache.remove(key)
        }
      }

      collected.result()
    }
  }

  private def scanBaselines(browserFilterOpt: Option[String]): Vector[BaselineSummary] = {
    val entries = scanResultsDirectories(config.reportDir, baselineCache)(parseBaseline)
    val sorted = entries.sortBy(b => (b.sortEpochSeconds, b.runId)).reverse
    browserFilterOpt match {
      case Some(browserFilter) => sorted.filter(_.browser.equalsIgnoreCase(browserFilter))
      case None                => sorted
    }
  }

  private def scanOfficialBaselines(browserFilterOpt: Option[String]): Vector[OfficialBaselineSummary] = {
    val entries = scanResultsDirectories(config.baselineDir, officialBaselineCache)(parseOfficialBaseline)
    val sorted = entries.sortBy(_.browser.toLowerCase(Locale.ROOT))
    browserFilterOpt match {
      case Some(browserFilter) => sorted.filter(_.browser.equalsIgnoreCase(browserFilter))
      case None                => sorted
    }
  }

  private def parseResultsJson(resultsFile: Path): Option[ParsedResultsJson] = {
    try {
      val raw = new String(Files.readAllBytes(resultsFile), StandardCharsets.UTF_8)
      val root = new JsonParser().parse(raw).getAsJsonObject
      val isChangeOnly = root.has("change-tests") && !root.has("css21-reftests")
      if (isChangeOnly || !root.has("css21-reftests")) {
        None
      } else {
        val metaObj = if (root.has("meta") && root.get("meta").isJsonObject) root.getAsJsonObject("meta") else null
        val reftestsObj = root.getAsJsonObject("css21-reftests")
        val resultsArr = reftestsObj.getAsJsonArray("results")

        var passCount = 0
        val pairs = Vector.newBuilder[(String, Boolean)]
        for (i <- 0 until resultsArr.size()) {
          val item = resultsArr.get(i).getAsJsonObject
          val id = item.get("id").getAsString
          val pass = item.get("pass").getAsBoolean
          if (pass) {
            passCount += 1
          }
          pairs += (id -> pass)
        }

        val totalCount = if (reftestsObj.has("totalCount") && reftestsObj.get("totalCount").isJsonPrimitive) {
          reftestsObj.get("totalCount").getAsInt
        } else {
          resultsArr.size()
        }

        val resultsMapObj = new JsonObject()
        pairs.result().sortBy(_._1).foreach { case (id, pass) =>
          resultsMapObj.addProperty(id, if (pass) "PASS" else "FAIL")
        }

        Some(ParsedResultsJson(metaObj, passCount, totalCount, resultsMapObj))
      }
    } catch {
      case NonFatal(_) => None
    }
  }

  private def parseBaseline(
    runId: String,
    resultsFile: Path,
    lastModifiedMs: Long,
    fileSize: Long
  ): Option[BaselineSummary] = {
    parseResultsJson(resultsFile).map { parsed =>
      val browser = if (parsed.metaObj != null && parsed.metaObj.has("browser") && parsed.metaObj.get("browser").isJsonPrimitive) {
        val b = parsed.metaObj.get("browser").getAsString.trim
        if (b.nonEmpty) b else "unknown"
      } else {
        "unknown"
      }

      val (timestamp, sortEpochSeconds) = parseTimestamp(runId, parsed.metaObj, lastModifiedMs)

      val projectedObj = new JsonObject()
      projectedObj.addProperty("runId", runId)
      projectedObj.addProperty("browser", browser)
      projectedObj.add("results", parsed.resultsMapObj)
      val projectedBytes = gson.toJson(projectedObj).getBytes(StandardCharsets.UTF_8)

      BaselineSummary(
        runId = runId,
        timestamp = timestamp,
        sortEpochSeconds = sortEpochSeconds,
        browser = browser,
        passCount = parsed.passCount,
        totalCount = parsed.totalCount,
        projectedResultsBytes = projectedBytes
      )
    }
  }

  private def parseOfficialBaseline(
    browser: String,
    resultsFile: Path,
    lastModifiedMs: Long,
    fileSize: Long
  ): Option[OfficialBaselineSummary] = {
    parseResultsJson(resultsFile).map { parsed =>
      val timestamp = parseOfficialTimestamp(parsed.metaObj, lastModifiedMs)

      val projectedObj = new JsonObject()
      projectedObj.addProperty("runId", s"official/$browser")
      projectedObj.addProperty("kind", "official")
      projectedObj.addProperty("browser", browser)
      projectedObj.addProperty("passCount", Integer.valueOf(parsed.passCount))
      projectedObj.addProperty("totalCount", Integer.valueOf(parsed.totalCount))
      projectedObj.add("results", parsed.resultsMapObj)
      val projectedBytes = gson.toJson(projectedObj).getBytes(StandardCharsets.UTF_8)

      OfficialBaselineSummary(
        browser = browser,
        timestamp = timestamp,
        passCount = parsed.passCount,
        totalCount = parsed.totalCount,
        projectedResultsBytes = projectedBytes
      )
    }
  }

  private def handleStaticFile(
    exchange: HttpExchange,
    rootDir: Path,
    rawRelPath: String,
    isHead: Boolean,
    allowDirectoryListing: Boolean = false,
    mountPrefix: String = ""
  ): Unit = {
    if (isUnsafeRawSegment(rawRelPath)) {
      sendJsonError(exchange, 403, "Forbidden path", isHead)
    } else {
      decodeSegment(rawRelPath) match {
        case Left(msg) =>
          sendJsonError(exchange, 400, msg, isHead)
        case Right(decoded) =>
          if (decoded.contains('\\') || decoded.contains('\u0000') || hasDotDotSegment(decoded)) {
            sendJsonError(exchange, 403, "Forbidden path", isHead)
          } else {
            val cleanRel = decoded.dropWhile(_ == '/')
            val rootNorm = rootDir.toAbsolutePath.normalize()
            if (cleanRel.isEmpty) {
              if (!allowDirectoryListing) {
                sendJsonError(exchange, 404, "Not found", isHead)
              } else if (!Files.isDirectory(rootNorm)) {
                sendJsonError(exchange, 404, "Static root directory not found", isHead)
              } else {
                val rootReal = rootNorm.toRealPath()
                sendDirectoryIndex(exchange, rootReal, rootReal, Seq.empty, mountPrefix, isHead)
              }
            } else if (!Files.isDirectory(rootNorm)) {
              sendJsonError(exchange, 404, "Static root directory not found", isHead)
            } else {
              val resolved = rootNorm.resolve(cleanRel).normalize()
              if (!resolved.startsWith(rootNorm)) {
                sendJsonError(exchange, 403, "Forbidden path", isHead)
              } else if (!Files.exists(resolved)) {
                sendJsonError(exchange, 404, s"File not found: $cleanRel", isHead)
              } else {
                val rootReal = rootNorm.toRealPath()
                val targetReal = resolved.toRealPath()
                if (!targetReal.startsWith(rootReal)) {
                  sendJsonError(exchange, 403, "Forbidden path", isHead)
                } else if (Files.isDirectory(targetReal)) {
                  if (!allowDirectoryListing) {
                    sendJsonError(exchange, 404, s"File not found: $cleanRel", isHead)
                  } else {
                    val relSegments = if (resolved == rootNorm) {
                      Seq.empty
                    } else {
                      val relPath = rootNorm.relativize(resolved)
                      (0 until relPath.getNameCount).map(i => relPath.getName(i).toString)
                    }
                    sendDirectoryIndex(exchange, rootReal, targetReal, relSegments, mountPrefix, isHead)
                  }
                } else if (Files.isRegularFile(targetReal)) {
                  val mime = contentTypeForPath(targetReal)
                  val extraHeaders = loadSidecarHeaders(rootReal, targetReal)
                  sendFile(exchange, targetReal, mime, extraHeaders, isHead)
                } else {
                  sendJsonError(exchange, 404, s"File not found: $cleanRel", isHead)
                }
              }
            }
          }
      }
    }
  }

  private def sendDirectoryIndex(
    exchange: HttpExchange,
    rootReal: Path,
    dirReal: Path,
    relSegments: Seq[String],
    mountPrefix: String,
    isHead: Boolean
  ): Unit = {
    val entries = Vector.newBuilder[DirectoryEntry]
    val stream = Files.list(dirReal)
    try {
      stream.iterator().asScala.foreach { child =>
        try {
          if (Files.exists(child)) {
            val childReal = child.toRealPath()
            if (childReal.startsWith(rootReal)) {
              val isDir = Files.isDirectory(childReal)
              val lastModifiedMs = Files.getLastModifiedTime(childReal).toMillis
              val size = if (isDir) -1L else Files.size(childReal)
              entries += DirectoryEntry(
                name = child.getFileName.toString,
                isDirectory = isDir,
                lastModifiedMs = lastModifiedMs,
                size = size
              )
            }
          }
        } catch {
          case NonFatal(_) =>
        }
      }
    } finally {
      stream.close()
    }

    val sortedEntries = entries.result().sortBy(e => (e.lastModifiedMs, e.name))

    val currentPath = if (relSegments.isEmpty) {
      s"$mountPrefix/"
    } else {
      s"$mountPrefix/${relSegments.mkString("/")}/"
    }

    val parentRow = if (relSegments.nonEmpty) {
      val parentHref = if (relSegments.size == 1) {
        s"$mountPrefix/"
      } else {
        s"$mountPrefix/${encodePathSegments(relSegments.init)}/"
      }
      s"""<tr><td><a href="${escapeHtml(parentHref)}"><code>../</code></a></td><td>-</td><td>-</td></tr>"""
    } else {
      ""
    }

    val entryRows = sortedEntries.map { entry =>
      val suffix = if (entry.isDirectory) "/" else ""
      val href = s"$mountPrefix/${encodePathSegments(relSegments :+ entry.name)}$suffix"
      val displayName = escapeHtml(entry.name + suffix)
      val modifiedIso = DateTimeFormatter.ISO_INSTANT.format(
        Instant.ofEpochMilli(entry.lastModifiedMs).truncatedTo(ChronoUnit.SECONDS)
      )
      val sizeText = if (entry.isDirectory) "-" else s"${entry.size} B"
      s"""<tr><td><a href="${escapeHtml(href)}"><code>$displayName</code></a></td><td>$modifiedIso</td><td>$sizeText</td></tr>"""
    }

    val allRows = (if (parentRow.nonEmpty) Seq(parentRow) else Seq.empty) ++ entryRows
    val tbodyContent = allRows.mkString("\n      ")

    val html =
      s"""<!DOCTYPE html>
         |<html lang="en">
         |<head>
         |  <meta charset="utf-8" />
         |  <title>Index of ${escapeHtml(currentPath)}</title>
         |  <style>
         |    body { font-family: system-ui, -apple-system, sans-serif; margin: 2rem; line-height: 1.5; }
         |    table { border-collapse: collapse; width: 100%; max-width: 960px; }
         |    th, td { border: 1px solid #d0d7de; padding: 0.5rem 0.75rem; text-align: left; }
         |    th { background: #f6f8fa; }
         |    code { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
         |  </style>
         |</head>
         |<body>
         |  <h1>Index of ${escapeHtml(currentPath)}</h1>
         |  <p><a href="/">Routes</a></p>
         |  <table>
         |    <thead>
         |      <tr><th>Name</th><th>Modified (UTC)</th><th>Size</th></tr>
         |    </thead>
         |    <tbody>
         |      $tbodyContent
         |    </tbody>
         |  </table>
         |</body>
         |</html>
         |""".stripMargin

    val bytes = html.getBytes(StandardCharsets.UTF_8)
    sendBytes(exchange, 200, HtmlContentType, bytes, isHead)
  }

  private def decodeSegment(raw: String): Either[String, String] = {
    try {
      Right(URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name()))
    } catch {
      case _: IllegalArgumentException => Left("Malformed URL encoding")
    }
  }

  private def extractQueryParam(rawQuery: String, key: String): Option[String] = {
    if (rawQuery == null || rawQuery.isEmpty) {
      None
    } else {
      rawQuery
        .split('&')
        .iterator
        .flatMap { pair =>
          val eqIdx = pair.indexOf('=')
          if (eqIdx >= 0) {
            val k = URLDecoder.decode(pair.substring(0, eqIdx), StandardCharsets.UTF_8.name())
            val v = URLDecoder.decode(pair.substring(eqIdx + 1), StandardCharsets.UTF_8.name())
            if (k == key) Some(v.trim).filter(_.nonEmpty) else None
          } else {
            None
          }
        }
        .toSeq
        .headOption
    }
  }

  private def drainRequestBody(exchange: HttpExchange): Unit = {
    val is = exchange.getRequestBody
    if (is != null) {
      try {
        val buf = new Array[Byte](256)
        while (is.read(buf) != -1) {}
      } catch {
        case _: IOException =>
      } finally {
        try is.close() catch { case _: IOException => }
      }
    }
  }

  private def sendJsonError(exchange: HttpExchange, status: Int, message: String, isHead: Boolean): Unit = {
    val obj = new JsonObject()
    obj.addProperty("error", message)
    val bytes = gson.toJson(obj).getBytes(StandardCharsets.UTF_8)
    sendBytes(exchange, status, JsonContentType, bytes, isHead)
  }

  private def sendBytes(
    exchange: HttpExchange,
    status: Int,
    contentType: String,
    bytes: Array[Byte],
    isHead: Boolean
  ): Unit = {
    val headers = exchange.getResponseHeaders
    headers.set("Content-Type", contentType)
    if (isHead) {
      headers.set("Content-Length", bytes.length.toString)
      exchange.sendResponseHeaders(status, -1L)
    } else if (bytes.nonEmpty) {
      exchange.sendResponseHeaders(status, bytes.length.toLong)
      val os = exchange.getResponseBody
      try {
        os.write(bytes)
      } finally {
        os.close()
      }
    } else {
      exchange.sendResponseHeaders(status, 0L)
      exchange.getResponseBody.close()
    }
  }

  private def sendFile(
    exchange: HttpExchange,
    file: Path,
    contentType: String,
    extraHeaders: Seq[(String, String)],
    isHead: Boolean
  ): Unit = {
    val size = Files.size(file)
    val headers = exchange.getResponseHeaders
    headers.set("Content-Type", contentType)
    extraHeaders.foreach { case (name, value) =>
      if (name.equalsIgnoreCase("content-type")) {
        headers.set("Content-Type", value)
      } else {
        headers.add(name, value)
      }
    }
    if (isHead) {
      headers.set("Content-Length", size.toString)
      exchange.sendResponseHeaders(200, -1L)
    } else if (size > 0L) {
      exchange.sendResponseHeaders(200, size)
      val os = exchange.getResponseBody
      try {
        Files.copy(file, os)
      } finally {
        os.close()
      }
    } else {
      exchange.sendResponseHeaders(200, 0L)
      exchange.getResponseBody.close()
    }
  }
}
