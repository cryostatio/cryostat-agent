/*
 * Copyright The Cryostat Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.cryostat.agent;

import java.io.IOException;
import java.io.StringReader;
import java.lang.management.ManagementFactory;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserPrincipal;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.cryostat.libcryostat.templates.TemplateType;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import jdk.jfr.Configuration;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Recording;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class FlightRecorderHelper {

    private static final String START_FLIGHT_RECORDING = "-XX:StartFlightRecording";
    private static final Pattern DUMP_FILE_NAME =
            Pattern.compile(
                    "^hotspot-pid-(\\d+)-id-(\\d+)-\\d{4}_\\d{2}_\\d{2}_\\d{2}_\\d{2}_\\d{2}\\.jfr$");

    private static final Logger LOG = LoggerFactory.getLogger(FlightRecorderHelper.class);

    private final Logger log = LoggerFactory.getLogger(getClass());

    /**
     * Takes a snapshot of the data currently held by all active recordings.
     *
     * @return the snapshot recording, or empty if there was no data to capture
     */
    public Optional<Recording> createSnapshot() {
        Recording snapshot = FlightRecorder.getFlightRecorder().takeSnapshot();
        if (snapshot.getSize() == 0) {
            log.warn("No active recordings");
            snapshot.close();
            return Optional.empty();
        }
        return Optional.of(snapshot);
    }

    /**
     * Creates a recording, not yet started, configured by the contents of a custom {@code .jfc}
     * event template.
     *
     * @throws ParseException if the template is not a well-formed event configuration
     */
    public Recording createRecordingWithCustomTemplate(String template)
            throws IOException, ParseException {
        Recording recording = new Recording(Configuration.create(new StringReader(template)));
        recording.setToDisk(true);
        return recording;
    }

    /**
     * Creates a recording, not yet started, configured by a template already known to this JVM,
     * named or labelled {@code templateNameOrLabel}. The pseudo-template {@code ALL} enables every
     * event type registered with the {@code FlightRecorder} at its default settings.
     *
     * @return the recording and the template it was configured by, or empty if no such template is
     *     known
     */
    public Optional<TemplatedRecording> createRecordingWithPredefinedTemplate(
            String templateNameOrLabel) {
        if ("ALL".equals(templateNameOrLabel)) {
            Map<String, String> allTemplate = new HashMap<>();
            FlightRecorder.getFlightRecorder()
                    .getEventTypes()
                    .forEach(
                            e -> {
                                e.getSettingDescriptors()
                                        .forEach(
                                                s -> {
                                                    allTemplate.put(
                                                            e.getName() + "#" + s.getName(),
                                                            s.getDefaultValue());
                                                });
                                allTemplate.put(e.getName() + "#enabled", "true");
                            });

            Recording recording = new Recording(allTemplate);
            recording.setToDisk(true);

            return Optional.of(
                    new TemplatedRecording(
                            new ConfigurationInfo(TemplateType.TARGET, "ALL", "ALL"), recording));
        } else {
            Optional<Configuration> opt = getTemplate(templateNameOrLabel);
            if (opt.isEmpty()) {
                log.error(
                        "Cannot start recording with template named or labelled {}",
                        templateNameOrLabel);
                return Optional.empty();
            }

            Configuration configuration = opt.get();
            Recording recording = new Recording(configuration.getSettings());
            recording.setToDisk(true);

            return Optional.of(
                    new TemplatedRecording(new ConfigurationInfo(configuration), recording));
        }
    }

    /** Looks up an event template known to this JVM by its name or its label. */
    public Optional<Configuration> getTemplate(String nameOrLabel) {
        Objects.requireNonNull(nameOrLabel);
        return Configuration.getConfigurations().stream()
                .filter(c -> c.getName().equals(nameOrLabel) || c.getLabel().equals(nameOrLabel))
                .findFirst();
    }

    /** Checks whether an event template with the given name or label is known to this JVM. */
    public boolean isValidTemplate(String nameOrLabel) {
        Objects.requireNonNull(nameOrLabel);
        return getTemplate(nameOrLabel).isPresent();
    }

    /** Returns every recording currently registered with the {@code FlightRecorder}. */
    public List<Recording> getRecordings() {
        return getRecordings(r -> true);
    }

    /**
     * Returns the recordings currently registered with the {@code FlightRecorder} that match the
     * given predicate, or nothing at all if flight recording is unavailable on this JVM.
     */
    public List<Recording> getRecordings(Predicate<Recording> predicate) {
        if (!FlightRecorder.isAvailable()) {
            log.error("FlightRecorder is unavailable");
            return List.of();
        }
        return FlightRecorder.getFlightRecorder().getRecordings().stream()
                .filter(predicate)
                .collect(Collectors.toList());
    }

    /** Looks up a currently registered recording by its JVM-local ID. */
    public Optional<Recording> getRecording(long id) {
        return getRecordings(r -> r.getId() == id).stream().findFirst();
    }

    /**
     * Finds the file the JVM wrote when a recording started by {@code -XX:StartFlightRecording}
     * with a directory as its {@code filename} was stopped. Such a recording reports no destination
     * through the API, and on newer JDKs it is closed as soon as it has been written out, so the
     * file can only be located by the name the JVM gives it, {@code hotspot-pid-<pid>-id-<recording
     * id>-<timestamp>.jfr}, within the directories named on the JVM command line. A recording
     * started by {@code jcmd} with a directory cannot be found this way, since that directory is
     * not recorded anywhere.
     */
    public Optional<Path> findStartupDumpFile(long recordingId) {
        return findDumpFile(
                getStartupDumpDirectories(), ProcessHandle.current().pid(), recordingId);
    }

    /**
     * Checks that a file found by {@link #findStartupDumpFile(long)} is still this JVM's own output
     * and has not been replaced since it was found. The directory it was found in may be shared
     * with other local users, so this is worth establishing again before the file is read.
     */
    public boolean isOwnDumpFile(Path file) {
        return currentUser().map(owner -> isOwnedRegularFile(file, owner)).orElse(false);
    }

    /** Returns the directories this JVM was told to write startup recording dumps into. */
    List<Path> getStartupDumpDirectories() {
        return parseStartupDumpDirectories(
                ManagementFactory.getRuntimeMXBean().getInputArguments(),
                ProcessHandle.current().pid());
    }

    /**
     * Collects the {@code filename} values of every {@code -XX:StartFlightRecording} argument,
     * expanded as the JVM expands them. The value may name either a file or a directory; it is
     * returned either way, and only a directory can hold a generated dump file.
     */
    static List<Path> parseStartupDumpDirectories(List<String> jvmArguments, long pid) {
        List<Path> directories = new ArrayList<>();
        for (String argument : jvmArguments) {
            if (!argument.startsWith(START_FLIGHT_RECORDING)
                    || argument.length() <= START_FLIGHT_RECORDING.length()) {
                continue;
            }
            char delimiter = argument.charAt(START_FLIGHT_RECORDING.length());
            if (delimiter != '=' && delimiter != ':') {
                continue;
            }
            String options = argument.substring(START_FLIGHT_RECORDING.length() + 1);
            for (String option : splitOptions(options)) {
                int equals = option.indexOf('=');
                if (equals < 0 || !"filename".equals(option.substring(0, equals))) {
                    continue;
                }
                String expanded = expandFilename(unquote(option.substring(equals + 1)), pid);
                if (expanded != null && !expanded.isEmpty()) {
                    try {
                        directories.add(Path.of(expanded).toAbsolutePath().normalize());
                    } catch (InvalidPathException e) {
                        continue;
                    }
                }
            }
        }
        return directories;
    }

    /**
     * Finds the newest dump file this JVM wrote for the given recording in any of the given
     * directories, as the user this JVM runs as.
     */
    static Optional<Path> findDumpFile(Collection<Path> directories, long pid, long recordingId) {
        Optional<UserPrincipal> owner = currentUser();
        if (owner.isEmpty()) {
            LOG.warn(
                    "Cannot determine which user this JVM runs as, so no recording dump file can"
                            + " be established to be its own output");
            return Optional.empty();
        }
        return findDumpFile(directories, pid, recordingId, owner.get());
    }

    /**
     * Finds the newest dump file written for the given recording of the given process in any of the
     * given directories. A file matching the name the JVM generates is only eligible if it can also
     * be established to be that JVM's own output rather than something an untrusted local user
     * planted or swapped in before it is served: it must be a regular file, not a symbolic link,
     * owned by {@code owner}, the user this JVM runs as. A dump directory may well be shared and
     * writable by others - any file another user creates there is owned by that other user, and is
     * ignored.
     *
     * @param owner the user whose files are trusted, being the one this JVM runs as
     * @return the candidate with the highest timestamp in its name, or empty if there is none
     */
    static Optional<Path> findDumpFile(
            Collection<Path> directories, long pid, long recordingId, UserPrincipal owner) {
        List<Path> candidates = new ArrayList<>();
        for (Path directory : directories) {
            if (!Files.isDirectory(directory)) {
                continue;
            }
            try (Stream<Path> files = Files.list(directory)) {
                files.filter(f -> isDumpFileOf(f, pid, recordingId))
                        .filter(f -> isOwnedRegularFile(f, owner))
                        .forEach(candidates::add);
            } catch (IOException | RuntimeException e) {
                continue;
            }
        }
        return candidates.stream().max(Comparator.comparing(FlightRecorderHelper::fileNameOf));
    }

    /**
     * Returns the user this JVM runs as, read from {@code /proc/self} where that is available so
     * that the answer is in the same terms as the owner of any other file, and looked up by the
     * {@code user.name} property otherwise. Empty if neither can establish it.
     */
    private static Optional<UserPrincipal> currentUser() {
        try {
            Path self = Path.of("/proc/self");
            if (Files.exists(self)) {
                return Optional.of(Files.getOwner(self));
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug("Failed to read the owner of /proc/self", e);
        }
        try {
            return Optional.of(
                    FileSystems.getDefault()
                            .getUserPrincipalLookupService()
                            .lookupPrincipalByName(System.getProperty("user.name")));
        } catch (IOException | RuntimeException e) {
            LOG.debug("Failed to look up the user this JVM runs as", e);
            return Optional.empty();
        }
    }

    /**
     * Checks that a file is a regular file owned by the given user, without following symbolic
     * links, so that neither a link planted under a dump file name nor a file written by another
     * user can stand in for this JVM's own output.
     */
    private static boolean isOwnedRegularFile(Path file, UserPrincipal owner) {
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    .isRegularFile()) {
                return false;
            }
            if (owner.equals(Files.getOwner(file, LinkOption.NOFOLLOW_LINKS))) {
                return true;
            }
            LOG.warn(
                    "Ignoring {}: it is named like a recording dump file of this JVM, but is not"
                            + " owned by the user this JVM runs as",
                    file);
            return false;
        } catch (IOException | RuntimeException e) {
            LOG.warn("Ignoring {}: cannot determine who owns it", file, e);
            return false;
        }
    }

    /** Returns the file's name component, or an empty string for a path that has none. */
    private static String fileNameOf(Path file) {
        Path name = file.getFileName();
        return name == null ? "" : name.toString();
    }

    /**
     * Checks whether a file's name is the one the JVM generates when dumping the given recording of
     * the given process.
     */
    private static boolean isDumpFileOf(Path file, long pid, long recordingId) {
        Matcher m = DUMP_FILE_NAME.matcher(fileNameOf(file));
        return m.matches()
                && Long.toString(pid).equals(m.group(1))
                && Long.toString(recordingId).equals(m.group(2));
    }

    /**
     * Splits a {@code -XX:StartFlightRecording} option list on commas, leaving commas within a
     * quoted value in place, as the JVM's own option parser does.
     */
    private static List<String> splitOptions(String options) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < options.length(); i++) {
            char c = options.charAt(i);
            if (quote != 0) {
                if (c == quote && options.charAt(i - 1) != '\\') {
                    quote = 0;
                }
                current.append(c);
            } else if (c == '"' || c == '\'') {
                quote = c;
                current.append(c);
            } else if (c == ',') {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    /** Strips one pair of matching surrounding single or double quotes from an option value. */
    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            if ((first == '"' || first == '\'') && value.charAt(value.length() - 1) == first) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    /**
     * Expands {@code %p} to the PID and {@code %%} to {@code %}, as the JVM does. A name containing
     * {@code %t} depends on the time at which it was expanded and cannot be reproduced, so null is
     * returned for it.
     */
    private static String expandFilename(String filename, long pid) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < filename.length(); i++) {
            char c = filename.charAt(i);
            if (c == '%' && i < filename.length() - 1) {
                char next = filename.charAt(i + 1);
                if (next == 't') {
                    return null;
                }
                if (next == '%') {
                    sb.append('%');
                    i++;
                } else if (next == 'p') {
                    sb.append(pid);
                    i++;
                } else {
                    sb.append(c);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    @SuppressFBWarnings({"EI_EXPOSE_REP", "CT_CONSTRUCTOR_THROW"})
    public static class TemplatedRecording {
        private final ConfigurationInfo configuration;
        private final Recording recording;

        public TemplatedRecording(ConfigurationInfo configuration, Recording recording) {
            this.configuration = Objects.requireNonNull(configuration);
            this.recording = Objects.requireNonNull(recording);
        }

        public ConfigurationInfo getConfigurationInfo() {
            return configuration;
        }

        public Recording getRecording() {
            return recording;
        }
    }

    @SuppressFBWarnings(
            value = "CT_CONSTRUCTOR_THROW",
            justification =
                    "Constructor only validates and stores immutable configuration metadata")
    public static class ConfigurationInfo {
        private final String name;
        private final String label;
        private final TemplateType type;

        public ConfigurationInfo(TemplateType type, String name, String label) {
            this.type = Objects.requireNonNull(type);
            this.name = Objects.requireNonNull(name);
            this.label = Objects.requireNonNull(label);
        }

        public ConfigurationInfo(Configuration configuration) {
            this(
                    TemplateType.TARGET,
                    requireConfiguration(configuration).getName(),
                    getConfigurationLabel(configuration));
        }

        private static Configuration requireConfiguration(Configuration configuration) {
            return Objects.requireNonNull(configuration);
        }

        private static String getConfigurationLabel(Configuration configuration) {
            return requireConfiguration(configuration).getLabel();
        }

        public String getName() {
            return name;
        }

        public String getLabel() {
            return label;
        }

        public TemplateType getType() {
            return type;
        }
    }

    public static class RecordingInfo {

        public final long id;
        public final String name;
        public final String state;
        public final Map<String, String> options;
        public final long startTime;
        public final long duration;
        public final boolean isContinuous;
        public final boolean toDisk;
        public final long maxSize;
        public final long maxAge;

        RecordingInfo(Recording rec) {
            this.id = rec.getId();
            this.name = rec.getName();
            this.state = rec.getState().name();
            this.options = rec.getSettings();
            if (rec.getStartTime() != null) {
                this.startTime = rec.getStartTime().toEpochMilli();
            } else {
                this.startTime = 0;
            }
            this.isContinuous = rec.getDuration() == null;
            this.duration = this.isContinuous ? 0 : rec.getDuration().toMillis();
            this.toDisk = rec.isToDisk();
            this.maxSize = rec.getMaxSize();
            if (rec.getMaxAge() != null) {
                this.maxAge = rec.getMaxAge().toMillis();
            } else {
                this.maxAge = 0;
            }
        }
    }
}
