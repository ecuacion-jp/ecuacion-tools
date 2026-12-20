/*
 * Copyright © 2012 ecuacion.jp (info@ecuacion.jp)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package jp.ecuacion.util.commandapi.service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jp.ecuacion.lib.core.exception.ViolationException;
import jp.ecuacion.lib.core.logging.DetailLogger;
import jp.ecuacion.lib.core.util.EmbeddedVariableUtil;
import jp.ecuacion.lib.core.util.PropertiesFileUtil;
import jp.ecuacion.splib.core.util.SplibLogUtil;
import jp.ecuacion.util.commandapi.config.CommandApiKeyFileLocator;
import jp.ecuacion.util.commandapi.dto.CommandApiResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Resolves a {@code scriptId} to its configured script file and executes it, enforcing the
 * access-control rules described on {@code CommandApiController}'s endpoints (the
 * {@code api-key-required} gate for the API-key-less GET endpoint, and each script's declared
 * {@code GET:} / {@code POST:} / {@code ALL:} allowed method).
 *
 * <p>{@code @RefreshScope} so {@code apiKeyRequired} (cached in a field at construction time,
 *     see the constructor) is re-read from the environment when this bean is recreated on
 *     refresh, rather than staying fixed for the process lifetime.</p>
 */
@Service
@RefreshScope
public class CommandApiService {

  private static final String PROP_API_KEY_REQUIRED =
      "jp.ecuacion.tool.command-api.api-key-required";

  /**
   * Upper bound, in seconds, on how long a script may run before it's forcibly killed (see
   * {@link #executeScript}). Defaults to {@value #DEFAULT_SCRIPT_TIMEOUT_SECONDS} when unset.
   * Without this, a hanging script (or a script hung by a crafted parameter) would occupy its
   * calling thread indefinitely, and repeated calls could exhaust the server's worker thread
   * pool.
   */
  private static final String PROP_SCRIPT_TIMEOUT_SECONDS =
      "jp.ecuacion.tool.command-api.script-timeout-seconds";

  private static final long DEFAULT_SCRIPT_TIMEOUT_SECONDS = 60;

  /**
   * Upper bound, in bytes, on how much of a script's stdout (and, independently, stderr) is
   * accumulated for the response (see {@link #startStreamReaderThread}). Defaults to
   * {@value #DEFAULT_SCRIPT_MAX_OUTPUT_BYTES} when unset. Without this, a script producing a
   * large amount of output (e.g. {@code cat}-ing a large file, or an infinite-output loop) could
   * exhaust the JVM heap holding it all for the response.
   */
  private static final String PROP_SCRIPT_MAX_OUTPUT_BYTES =
      "jp.ecuacion.tool.command-api.script-max-output-bytes";

  private static final long DEFAULT_SCRIPT_MAX_OUTPUT_BYTES = 1024 * 1024;

  private static final String PREFIX_GET = "GET:";
  private static final String PREFIX_POST = "POST:";
  private static final String PREFIX_ALL = "ALL:";

  /**
   * Matches the part unique to the {@link PropertySource} name Spring Boot assigns to a config
   * file loaded via {@code spring.config.name} (see {@code WebApplication}) — e.g. {@code "Config
   * resource 'class path resource [ecuacion-tool-command-api-scripts.properties]' via location
   * 'optional:classpath:/'"}, or {@code "Config resource 'file
   * [/path/to/app-conf/ecuacion-tool-command-api-scripts.properties]' via location ..."} when
   * loaded from a directory. The file name must directly follow the opening bracket or a path
   * separator (either OS's), so that a file whose name merely ends with it (e.g. {@code
   * foo-ecuacion-tool-command-api-scripts.properties}) does not match. Used to resolve
   * {@code scriptId} only from this dedicated file, not from the full merged {@link Environment}
   * (which also includes {@code application.properties},
   * JVM system properties, and OS environment variables) — otherwise a client-supplied
   * {@code scriptId} could coincidentally match an unrelated property/env var (e.g. {@code HOME},
   * {@code AWS_SECRET_ACCESS_KEY}) and leak its value via the "not found" error response.
   */
  private static final Pattern SCRIPT_PROPERTIES_SOURCE_NAME_PATTERN =
      Pattern.compile("[\\[/\\\\]ecuacion-tool-command-api-scripts\\.properties\\]");

  /**
   * Which HTTP method(s) a script definition allows on {@code execute}, expressed by an
   * optional {@code GET:} / {@code POST:} / {@code ALL:} prefix on the script definition's value
   * (case-insensitive); no prefix means {@link #POST}. Enforced identically on both
   * {@code api/key/execute} and {@code api/public/execute} (once the latter is
   * enabled via {@code api-key-required=false}) — the two endpoints differ only in whether an
   * {@code X-Api-Key} is required, not in which methods a script accepts.
   */
  private enum AllowedHttpMethod {
    GET, POST, ALL;

    boolean accepts(HttpMethod method) {
      return switch (this) {
        case GET -> method.equals(HttpMethod.GET);
        case POST -> method.equals(HttpMethod.POST);
        case ALL -> true;
      };
    }
  }

  private record ScriptDefinition(String scriptFilePath, AllowedHttpMethod allowedMethod) {
  }

  private ConfigurableEnvironment env;
  private DetailLogger dtlLogger = new DetailLogger(this);
  private final boolean apiKeyRequired;
  private final long scriptTimeoutSeconds;
  private final long scriptMaxOutputBytes;

  /**
   * Constructs a new instance.
   *
   * @throws IllegalStateException if {@code ecuacion-tool-command-api-scripts.properties} is
   *     missing altogether (no scriptId could ever be resolved), or if {@code api-key-required}
   *     is true
   *     (explicitly or by default) while {@code api-key-file-path} is unset (no scriptId could
   *     ever be executed through either endpoint) — both states leave this module unable to do
   *     anything useful, so startup is failed fast rather than deferring to a per-request error.
   */
  public CommandApiService(ConfigurableEnvironment env) {
    this.env = env;

    if (env.getPropertySources().stream()
        .noneMatch(CommandApiService::isScriptPropertiesSource)) {
      String message =
          "ecuacion-tool-command-api-scripts.properties was not found. Without it no scriptId "
              + "can ever be resolved, so this module cannot execute any script. Place the file "
              + "next to the deployed jar/war (e.g. under ./config/) or add it to the classpath.";
      dtlLogger.error(message);
      throw new IllegalStateException(message);
    }

    if (!env.containsProperty(PROP_API_KEY_REQUIRED)) {
      dtlLogger.warn("'" + PROP_API_KEY_REQUIRED + "' is not configured. Falling back to "
          + "the secure default (true): the api/public/execute GET endpoint (no API key "
          + "needed) is disabled; use api/key/execute with a valid 'X-Api-Key' header "
          + "instead. Set this property explicitly to silence this warning.");
    }

    this.apiKeyRequired = env.getProperty(PROP_API_KEY_REQUIRED, Boolean.class, true);

    this.scriptTimeoutSeconds =
        env.getProperty(PROP_SCRIPT_TIMEOUT_SECONDS, Long.class, DEFAULT_SCRIPT_TIMEOUT_SECONDS);
    if (this.scriptTimeoutSeconds <= 0) {
      String message = "'" + PROP_SCRIPT_TIMEOUT_SECONDS + "' must be a positive number of "
          + "seconds, but was " + this.scriptTimeoutSeconds + ".";
      dtlLogger.error(message);
      throw new IllegalStateException(message);
    }

    this.scriptMaxOutputBytes =
        env.getProperty(PROP_SCRIPT_MAX_OUTPUT_BYTES, Long.class, DEFAULT_SCRIPT_MAX_OUTPUT_BYTES);
    if (this.scriptMaxOutputBytes <= 0) {
      String message = "'" + PROP_SCRIPT_MAX_OUTPUT_BYTES + "' must be a positive number of "
          + "bytes, but was " + this.scriptMaxOutputBytes + ".";
      dtlLogger.error(message);
      throw new IllegalStateException(message);
    }

    if (this.apiKeyRequired && CommandApiKeyFileLocator.resolve(env) == null) {
      String message = "'" + PROP_API_KEY_REQUIRED
          + "' is true (either explicitly set, or defaulted for not "
          + "being configured), which disables the API-key-less api/public/execute "
          + "endpoint. But '" + CommandApiKeyFileLocator.PROP_API_KEY_FILE_PATH + "' is not "
          + "configured, and no '" + CommandApiKeyFileLocator.DEFAULT_FILE_NAME + "' file was "
          + "found in ./config/ or next to the deployed war either, so no key presented to "
          + "api/key/execute can ever match and no script can ever be executed through "
          + "either endpoint. Set '" + CommandApiKeyFileLocator.PROP_API_KEY_FILE_PATH
          + "', place a '" + CommandApiKeyFileLocator.DEFAULT_FILE_NAME + "' file there, or "
          + "set '" + PROP_API_KEY_REQUIRED + "=false' to allow api/public/execute " + "instead.";
      dtlLogger.error(message);
      throw new IllegalStateException(message);
    }
  }

  /**
   * Executes the script specified by {@code scriptId}, without requiring an API key.
   *
   * <p>Only reachable when {@code jp.ecuacion.tool.command-api.api-key-required=false} (default
   *     {@code true}) — this exists purely as a manual-testing convenience (e.g. from a browser
   *     or a bare {@code curl}, without having to set a header), not for production use. Once
   *     enabled, which scripts accept {@code requestMethod} here follows the exact same
   *     {@code GET:} / {@code POST:} / {@code ALL:} declaration as {@link #executeScriptByKey}
   *     (see {@link AllowedHttpMethod}) — this endpoint differs from that one only in requiring
   *     no {@code X-Api-Key}. For production access, use {@link #executeScriptByKey} instead.</p>
   *
   * @param requestMethod the HTTP method the request arrived on ({@code GET} or {@code POST}),
   *     checked against the script's declared {@code GET:} / {@code POST:} / {@code ALL:} prefix
   *     in {@code ecuacion-tool-command-api-scripts.properties}; no prefix means {@code POST} only.
   * @param scriptId It's the key to the script file path defined
   *     in {@code ecuacion-tool-command-api-scripts.properties}.<br>
   *     Since it's unsecure for API to be able to execute any scripts,
   *     executable scripts from API must be pre-defined.
   * @param parameters parameters given to the script.
   *     multiple parameters are able to be passed as comma-separated values.<br>
   *     When you pass parameters like {@code parameters=param1,param2},
   *     then {@code script.sh param1 param2} (or {@code script.bat param1 param2} on Windows)
   *     will be executed.
   *     (parameters are splitted at "," and each csv element will be an parameter.)
   * @throws Exception Exception
   */
  public CommandApiResponse executeScriptWithoutApiKey(HttpMethod requestMethod, String scriptId,
      @Nullable String parameters) throws Exception {

    if (apiKeyRequired) {
      throwException(HttpStatus.FORBIDDEN,
          "Access without an API key is disabled. Set '" + PROP_API_KEY_REQUIRED
              + "=false' to allow it, or use api/key/execute "
              + "with a valid 'X-Api-Key' header.");
    }

    return executeScript(requestMethod, scriptId, parameters);
  }

  /**
   * Executes the script specified by {@code scriptId}, on behalf of an API-key-authenticated
   * request.
   *
   * <p>Callers are expected to already sit behind ecuacion-splib-rest's
   *     {@code SplibApiKeyAuthenticationFilter} (checked against the application-registered
   *     {@code SplibApiKeyExpectedValueProvider} bean) — this method only enforces the script's
   *     own declared {@link AllowedHttpMethod} for {@code requestMethod} (see
   *     {@link AllowedHttpMethod}).</p>
   *
   * @param requestMethod the HTTP method the request arrived on ({@code GET} or {@code POST}),
   *     checked against the script's declared {@code GET:} / {@code POST:} / {@code ALL:} prefix
   *     in {@code ecuacion-tool-command-api-scripts.properties}; no prefix means {@code POST} only.
   * @param scriptId see {@link #executeScriptWithoutApiKey}
   * @param parameters see {@link #executeScriptWithoutApiKey}
   * @throws Exception Exception
   */
  public CommandApiResponse executeScriptByKey(HttpMethod requestMethod, String scriptId,
      @Nullable String parameters) throws Exception {

    return executeScript(requestMethod, scriptId, parameters);
  }

  /**
   * Resolve the script by {@code scriptId} and execute it with the given parameters.
   *
   * @param requestMethod the HTTP method the request arrived on, checked against the script's
   *     declared {@link AllowedHttpMethod} (see {@link #resolveScriptDefinition}); the same rule
   *     applies regardless of whether the caller came in via {@link #executeScriptWithoutApiKey}
   *     or {@link #executeScriptByKey}.
   * @param scriptId see {@link #executeScriptByKey}
   * @param parameters see {@link #executeScriptByKey}
   * @throws Exception Exception
   */
  private CommandApiResponse executeScript(HttpMethod requestMethod, String scriptId,
      @Nullable String parameters) throws Exception {

    dtlLogger.info("procedure started");

    // scriptId input validation. "+" (not "*"): an empty scriptId should fail here with a clear
    // "should consist of..." reason rather than falling through to a less specific "not found".
    if (!Pattern.compile("^[a-zA-Z0-9.\\-_]+$").matcher(scriptId).matches()) {
      throwException(HttpStatus.BAD_REQUEST,
          "String scriptId (" + scriptId + ") should consists of alphanumerics, '.', '-' and '_'.");
    }

    // Obtain the script definition from scriptId
    SplibLogUtil.info(dtlLogger, "scriptId      : " + scriptId, 1);
    ScriptDefinition scriptDefinition = resolveScriptDefinition(scriptId);
    if (scriptDefinition == null) {
      throwException(HttpStatus.BAD_REQUEST, "scriptId '" + scriptId + "' not found.");
    }

    Objects.requireNonNull(scriptDefinition);

    if (!scriptDefinition.allowedMethod().accepts(requestMethod)) {
      throwException(HttpStatus.FORBIDDEN,
          "scriptId '" + scriptId + "' does not allow " + requestMethod
              + " access. Add a matching 'GET:' / 'POST:' / 'ALL:' "
              + "prefix to its definition in ecuacion-tool-command-api-scripts.properties to "
              + "allow it.");
    }

    String scriptFilePath = scriptDefinition.scriptFilePath();

    // scriptFilePath input validation.
    // A path can legitimately contain non-ASCII characters (e.g. Japanese) and OS-specific
    // separators (Windows uses '\' and a drive-letter colon, e.g. "C:\scripts\script.bat"), so
    // this blocks a denylist of dangerous characters rather than restricting to an ASCII
    // whitelist. On Windows the script is run via "cmd.exe /c", which re-parses metacharacters
    // (e.g. '&', '|', '<', '>', '^', '%', quotes) within each argument of the command line,
    // allowing argument injection into cmd.exe itself; control characters (e.g. an embedded
    // newline) are blocked for the same reason. '$', '{', '}' are deliberately left unblocked:
    // they are needed for the "${VAR}" placeholder syntax resolved just below.
    if (Pattern.compile("[&|<>^%\"'\\p{Cntrl}]").matcher(scriptFilePath).find()) {
      throwServerConfigError(
          "scriptId '" + scriptId + "': registered script file path (" + scriptFilePath
              + ") must not contain any of '&', '|', '<', '>', '^', '%', '\"', a single quote, "
              + "or control characters.",
          "scriptId '" + scriptId + "' has an invalid script file path registered. "
              + "See the server log for details.");
    }

    // Resolve environment variables
    scriptFilePath = resolveEnvironmentVariables(scriptId, scriptFilePath);

    // Cause an error if scriptFilePath not found
    SplibLogUtil.trace(dtlLogger, "scriptFilePath: " + scriptFilePath, 1);
    File scriptFile = new File(scriptFilePath);
    if (!scriptFile.exists()) {
      throwServerConfigError(
          "scriptFilePath '" + scriptFilePath + "' not found. (scriptId '" + scriptId + "')",
          "scriptFilePath for scriptId '" + scriptId
              + "' was not found. See the server log for details.");
    }

    // Cause an error if scriptFilePath points to a directory rather than a file. A directory
    // passes both exists() and canExecute() (its executable bit / ACL means "traversable", not
    // "runnable"), and leaving this to Runtime.exec() below fails inconsistently across
    // platforms: on Linux/macOS the OS itself refuses to exec a directory (an IOException,
    // caught further down), but on Windows the script runs via "cmd.exe /c <path>", and
    // cmd.exe is itself a real, valid executable that starts successfully regardless, only
    // failing silently inside its own interpretation of the argument. Checking explicitly here
    // makes the failure mode (and the "Failed to start" message) the same on every platform.
    if (scriptFile.isDirectory()) {
      throwServerConfigError(
          "Failed to start scriptId '" + scriptId + "' (" + scriptFile.getAbsolutePath()
              + "): is a directory, not a file.",
          "Failed to start scriptId '" + scriptId + "'. See the server log for details.");
    }

    // Cause an error if scriptFilePath is not executable
    if (!scriptFile.canExecute()) {
      throwException(HttpStatus.INTERNAL_SERVER_ERROR,
          "scriptId '" + scriptId + "' is not executable. Check file permission.");
    }

    // Obtain paramsString
    String paramsString = parameters == null ? "" : parameters.replaceAll(",", " ");
    SplibLogUtil.trace(dtlLogger,
        "parameter(s)  : \" + (paramsString.equals(\"\") ? \"(not specified)", 1);

    // paramsString input validation.
    // On Windows the script is run via "cmd.exe /c", which re-parses metacharacters
    // (e.g. '&', '|', '<', '>', '^', '%', quotes) within each argument of the command line,
    // allowing argument injection into cmd.exe itself. Restricting to a safe character
    // whitelist prevents that. The same restriction is applied on all platforms so behavior
    // does not depend on which OS the server happens to run on.
    if (!Pattern.compile("^[a-zA-Z0-9 ./:_=@\\-]*$").matcher(paramsString).matches()) {
      throwException(HttpStatus.BAD_REQUEST, "String parameters (" + paramsString
          + ") should consists of alphanumerics, ' ', '.', '/', ':', '=', '@', '-' and '_'.");
    }

    // Execute script
    List<String> commandList = new ArrayList<>();
    if (isWindows()) {
      // Windows has no shebang mechanism, so the script is run via "cmd /c"
      // instead of being executed directly (e.g. script.bat).
      commandList.add("cmd.exe");
      commandList.add("/c");
    }
    commandList.add(scriptFile.getAbsolutePath());
    // String.split(" ") on an empty string returns {""}, which would otherwise pass a spurious
    // empty-string first argument to the script when no parameters were specified at all.
    if (!paramsString.isEmpty()) {
      commandList.addAll(Arrays.asList(paramsString.split(" ")));
    }

    Runtime runtime = Runtime.getRuntime();
    Process p;
    try {
      p = runtime.exec(commandList.toArray(new String[commandList.size()]));
    } catch (IOException e) {
      // scriptFile.canExecute() already passed, so this means the OS itself refused/failed to
      // start it (e.g. missing/invalid shebang interpreter, scriptFile is actually a directory,
      // or a permission check finer-grained than canExecute()'s) — a config/environment problem
      // on the server, not a client-caused error.
      throw serverConfigError(
          "Failed to start scriptId '" + scriptId + "' (" + scriptFile.getAbsolutePath() + "): "
              + e.getMessage(),
          "Failed to start scriptId '" + scriptId + "'. See the server log for details.");
    }
    SplibLogUtil.debug(dtlLogger,
        "command start : " + scriptFile.getAbsolutePath() + " " + paramsString, 1);

    // Read the script's standard output and standard error, logging them and collecting them
    // for the response. Both streams are consumed concurrently, each on its own thread, rather
    // than synchronously here before waitFor(): reading them one after another can deadlock the
    // child process if the buffer of the not-yet-read stream fills up, and reading either of
    // them synchronously would also block this thread indefinitely if the script hangs without
    // closing that stream (which the timeout handling below relies on being able to interrupt).
    List<String> stdoutLines = new ArrayList<>();
    AtomicReference<IOException> stdoutException = new AtomicReference<>();
    AtomicBoolean stdoutTruncated = new AtomicBoolean();
    Thread stdoutThread = startStreamReaderThread(p.getInputStream(), "stdout", stdoutLines,
        stdoutException, stdoutTruncated);

    List<String> stderrLines = new ArrayList<>();
    AtomicReference<IOException> stderrException = new AtomicReference<>();
    AtomicBoolean stderrTruncated = new AtomicBoolean();
    Thread stderrThread = startStreamReaderThread(p.getErrorStream(), "stderr", stderrLines,
        stderrException, stderrTruncated);

    // Bound how long a script may run: without this, a hanging script (or a script hung by a
    // crafted parameter) would occupy this thread indefinitely, and repeated calls could
    // exhaust the server's worker thread pool. destroyForcibly() closes the process's streams,
    // which is what unblocks the reader threads above if the script produced no (or partial)
    // output.
    boolean finishedInTime = p.waitFor(scriptTimeoutSeconds, TimeUnit.SECONDS);
    if (!finishedInTime) {
      // scriptFile is run through its shebang interpreter (e.g. bash), so p is that interpreter
      // process, not necessarily the actual workload: a shell script whose last line is a single
      // command isn't always exec-replaced by the shell, in which case the workload runs as a
      // child of p. Killing only p then leaves that child holding the stdout/stderr pipes open,
      // and the reader threads above would block on read() forever. Kill the whole descendant
      // tree first so those pipes actually close.
      p.descendants().forEach(ProcessHandle::destroyForcibly);
      p.destroyForcibly();
      stdoutThread.join();
      stderrThread.join();
      throwException(HttpStatus.GATEWAY_TIMEOUT,
          "scriptId '" + scriptId + "' did not finish within " + scriptTimeoutSeconds
              + " second(s) and was forcibly terminated.");
    }

    final int rtn = p.exitValue();

    // Both reader threads only ever write to their own lines list, and always complete (either
    // via the join() above, on the timeout path, or here) before that list is read after this
    // point, so no further synchronization is needed. Joined before destroy() below: the process
    // has already exited, but its output may not be fully drained from the pipe yet, and
    // destroy() closing the streams while a reader thread is still mid-read would surface as a
    // spurious "Stream closed" IOException there.
    stdoutThread.join();
    stderrThread.join();
    p.destroy();
    if (stdoutException.get() != null) {
      throw new RuntimeException(stdoutException.get());
    }

    if (stderrException.get() != null) {
      throw new RuntimeException(stderrException.get());
    }

    SplibLogUtil.trace(dtlLogger, "return code   : " + rtn, 1);
    dtlLogger.info("procedure finished successfully");

    // Return the return code plus the script's captured output in a json format. "*Truncated"
    // is included only when output actually was truncated, rather than always being present as
    // "false", so the common (untruncated) case isn't cluttered with a field that never matters.
    return new CommandApiResponse(rtn,
        String.join(System.lineSeparator(), stdoutLines),
        String.join(System.lineSeparator(), stderrLines),
        stdoutTruncated.get() ? Boolean.TRUE : null,
        stderrTruncated.get() ? Boolean.TRUE : null);
  }

  @SuppressWarnings("null")
  private boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
  }

  /**
   * Starts and returns a thread that reads {@code stream} line by line into {@code lines}
   * (logging each line at TRACE, prefixed with {@code streamLabel}), recording any read failure
   * into {@code exceptionRef} rather than throwing it (the thread has no caller to propagate to).
   *
   * <p>Once the total size of lines already added to {@code lines} reaches
   * {@link #scriptMaxOutputBytes}, further lines are logged (still) but no longer added to
   * {@code lines}, and {@code truncated} is set — this bounds how much of a large-output script
   * gets held in memory for the response. Reading continues regardless (to keep draining the
   * stream, which the child process needs in order to make progress at all), just without
   * growing {@code lines} further.</p>
   *
   * @param streamLabel {@code "stdout"} or {@code "stderr"}, purely for the log line prefix
   */
  private Thread startStreamReaderThread(InputStream stream, String streamLabel, List<String> lines,
      AtomicReference<IOException> exceptionRef, AtomicBoolean truncated) {
    Thread thread = new Thread(() -> {
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(stream, Charset.defaultCharset()))) {
        String line;
        long accumulatedBytes = 0;
        while ((line = reader.readLine()) != null) {
          SplibLogUtil.trace(dtlLogger, streamLabel + "        : " + line, 1);
          if (!truncated.get()) {
            long lineBytes = line.getBytes(Charset.defaultCharset()).length;
            if (accumulatedBytes + lineBytes > scriptMaxOutputBytes) {
              truncated.set(true);
            } else {
              accumulatedBytes += lineBytes;
              lines.add(line);
            }
          }
        }
      } catch (IOException e) {
        exceptionRef.set(e);
      }
    });
    thread.start();
    return thread;
  }

  /**
   * Returns whether {@code source} is backed by
   * {@code ecuacion-tool-command-api-scripts.properties}, wherever it was loaded from (see
   * {@link #SCRIPT_PROPERTIES_SOURCE_NAME_PATTERN}).
   */
  private static boolean isScriptPropertiesSource(PropertySource<?> source) {
    return SCRIPT_PROPERTIES_SOURCE_NAME_PATTERN.matcher(source.getName()).find();
  }

  /**
   * Resolves {@code scriptId} to a {@link ScriptDefinition}, consulting only the
   * {@link PropertySource}s backed by {@code ecuacion-tool-command-api-scripts.properties} (see
   * {@link #SCRIPT_PROPERTIES_SOURCE_NAME_PATTERN}) rather than the full merged
   * {@link org.springframework.core.env.Environment}.
   *
   * <p>Iterates {@code env.getPropertySources()} in priority order so that, if the file is
   * present at more than one of Spring Boot's search locations (e.g. bundled on the classpath
   * and also dropped in {@code ./config/} next to the deployed jar/war for an ops override),
   * the higher-priority one wins — matching how {@code spring.config.name} multi-location
   * resolution already behaves for every other property.</p>
   *
   * @param scriptId the client-supplied script identifier
   * @return the configured script definition, or {@code null} if no matching, dedicated
   *     property source defines {@code scriptId}
   */
  private @Nullable ScriptDefinition resolveScriptDefinition(String scriptId) {
    for (PropertySource<?> source : env.getPropertySources()) {
      if (!isScriptPropertiesSource(source)) {
        continue;
      }

      Object value = source.getProperty(scriptId);
      if (value != null) {
        return parseScriptDefinition(value.toString());
      }
    }

    return null;
  }

  /**
   * Splits a script definition's raw property value into its script file path and its
   * {@link AllowedHttpMethod}, based on an optional, case-insensitive {@code GET:} / {@code
   * POST:} / {@code ALL:} literal prefix; no recognized prefix means the whole value is the path
   * and {@link AllowedHttpMethod#POST}. Case-insensitivity is done by upper-casing (with
   * {@link Locale#ROOT}, so behavior does not depend on the server's default locale) the same
   * number of leading characters as the prefix and comparing that against the prefix itself,
   * rather than by splitting on the first colon — so it can never misfire on a script path that
   * itself starts with a colon (e.g. a Windows drive letter like {@code C:\...}): no such path's
   * upper-cased leading characters equal {@code "GET:"}, {@code "POST:"}, or {@code "ALL:"}.
   */
  private ScriptDefinition parseScriptDefinition(String rawValue) {
    if (hasPrefix(rawValue, PREFIX_GET)) {
      return new ScriptDefinition(rawValue.substring(PREFIX_GET.length()), AllowedHttpMethod.GET);

    } else if (hasPrefix(rawValue, PREFIX_POST)) {
      return new ScriptDefinition(rawValue.substring(PREFIX_POST.length()), AllowedHttpMethod.POST);

    } else if (hasPrefix(rawValue, PREFIX_ALL)) {
      return new ScriptDefinition(rawValue.substring(PREFIX_ALL.length()), AllowedHttpMethod.ALL);

    } else {
      return new ScriptDefinition(rawValue, AllowedHttpMethod.POST);
    }
  }

  /**
   * Checks whether {@code rawValue} starts with {@code prefix}, case-insensitively.
   *
   * @param prefix an upper-case literal, e.g. {@link #PREFIX_GET}
   * @return {@code true} if {@code rawValue}'s leading {@code prefix.length()} characters,
   *     upper-cased, equal {@code prefix}
   */
  private boolean hasPrefix(String rawValue, String prefix) {
    if (rawValue.length() < prefix.length()) {
      return false;
    }

    return rawValue.substring(0, prefix.length()).toUpperCase(Locale.ROOT).equals(prefix);
  }

  /**
   * Searches {@code ${NAME}} format (not {@code $NAME}) and replaces it with the resolved
   * property value from {@code env} - application.properties, OS environment variables, JVM
   * system properties, command-line arguments, or any other source Spring Boot's Environment
   * abstraction can resolve. Unlike scriptId resolution (see
   * {@link #SCRIPT_PROPERTIES_SOURCE_NAME_PATTERN}), it's fine to consult the full merged
   * Environment here: the string being resolved is an administrator-authored
   * {@code script.<id>} value in {@code ecuacion-tool-command-api-scripts.properties}, not
   * client input, so there's no risk of an attacker-chosen {@code ${NAME}} leaking an unrelated
   * property's value.
   *
   * @param scriptId the scriptId {@code string} was configured under, used only to identify
   *     which script definition is misconfigured if resolution fails
   * @param string any string
   * @return string with {@code ${NAME}} placeholders resolved
   */
  private String resolveEnvironmentVariables(String scriptId, String string) {
    Function<String, String> func = env::getProperty;
    try {
      return EmbeddedVariableUtil.getVariableReplacedString(string, "${", "}", func);
    } catch (ViolationException e) {
      // Thrown for a malformed "${...}" (unmatched braces) or a referenced environment
      // variable that isn't set — both are a misconfigured script.<id> entry in
      // ecuacion-tool-command-api-scripts.properties, not a client-caused error.
      throw serverConfigError(
          "Failed to resolve environment variable(s) for scriptId '" + scriptId + "' (" + string
              + "): " + describeViolations(e),
          "Failed to resolve environment variable(s) for scriptId '" + scriptId
              + "'. See the server log for details.");
    }
  }

  /**
   * Throws a {@link ResponseStatusException} carrying {@code message}.
   *
   * <p>Logging this happens centrally in {@code SplibRestExceptionHandler.
   * handleExceptionInternal} (in {@code ecuacion-splib-rest}), not here — every
   * {@code ResponseStatusException} reaching that handler is logged there (4xx at WARN, other
   * statuses at ERROR), regardless of which application/service threw it.</p>
   *
   * @param status the HTTP status to respond with
   * @param message the detail message set on the thrown exception
   */
  private void throwException(HttpStatus status, String message) {
    throw newResponseStatusException(status, message);
  }

  /**
   * Builds (without throwing) a {@link ResponseStatusException} carrying {@code message}.
   *
   * <p>Used instead of {@link #throwException} at call sites inside a non-{@code void} method
   * where the compiler's definite-return check requires a {@code return} statement — writing
   * {@code throw newResponseStatusException(...)} satisfies that check without the enclosing
   * method having to fake a return value.</p>
   *
   * @param status the HTTP status to respond with
   * @param message the detail message set on the returned exception
   */
  private ResponseStatusException newResponseStatusException(HttpStatus status, String message) {
    return new ResponseStatusException(status, message);
  }

  /**
   * Builds (without throwing) a {@link ResponseStatusException} reporting a server-side
   * config/environment problem (always {@link HttpStatus#INTERNAL_SERVER_ERROR}), for a failure
   * whose full detail (e.g. a resolved absolute file path, or which environment variable is
   * missing) must not reach the client — such detail would leak server-side filesystem layout to
   * whoever holds a valid API key (or, when {@code api-key-required=false}, to anyone).
   *
   * <p>{@code logDetail} is logged here directly (at ERROR) so an operator can still diagnose the
   * failure from the server log; {@code clientMessage} is what the API caller actually receives,
   * and must not itself contain any such detail.</p>
   *
   * @param logDetail the full failure detail, logged server-side only
   * @param clientMessage the detail message set on the returned exception, safe to expose to the
   *     API caller
   */
  private ResponseStatusException serverConfigError(String logDetail, String clientMessage) {
    dtlLogger.error(logDetail);
    return newResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, clientMessage);
  }

  /**
   * Throws the {@link ResponseStatusException} {@link #serverConfigError} builds. See that
   * method's javadoc.
   *
   * @param logDetail see {@link #serverConfigError}
   * @param clientMessage see {@link #serverConfigError}
   */
  private void throwServerConfigError(String logDetail, String clientMessage) {
    throw serverConfigError(logDetail, clientMessage);
  }

  /**
   * Renders a {@link ViolationException}'s violations as a single human-readable string, joining
   * multiple violations (rare in practice) with {@code "; "}.
   */
  private String describeViolations(ViolationException e) {
    return e.getViolations().getBusinessViolations().stream()
        .map(v -> PropertiesFileUtil.getMessage(Locale.ROOT, v.getMessageId(), v.getMessageArgs()))
        .collect(Collectors.joining("; "));
  }
}
