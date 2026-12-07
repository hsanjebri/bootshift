package dev.bootshift.scan;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.jspecify.annotations.Nullable;

/**
 * The parts of a {@code pom.xml} the scanner needs. Read with StAX, with DTDs and external
 * entities off. Profiles are ignored, and parents are not fetched: only what the file says.
 *
 * @param parent       the {@code <parent>}, if any
 * @param properties   {@code <project><properties>}
 * @param dependencies {@code <project><dependencies>}
 * @param managed      {@code <project><dependencyManagement><dependencies>}
 * @param plugins      {@code <project><build><plugins>}
 * @param modules      {@code <project><modules>}
 */
public record Pom(@Nullable Coordinates parent, String packaging, Map<String, String> properties, List<Coordinates> dependencies,
           List<Coordinates> managed, List<Coordinates> plugins, List<String> modules) {

    static final long MAX_BYTES = 2L * 1024 * 1024;
    private static final Pattern REFERENCE = Pattern.compile("\\$\\{([^}]+)}");

    /** {@code version}, {@code scope} and {@code type} are null when not written. */
    public record Coordinates(String groupId, String artifactId, @Nullable String version, @Nullable String scope,
                       @Nullable String type) {

        public boolean is(String group, String artifact) {
            return group.equals(groupId) && artifact.equals(artifactId);
        }
    }

    public static final class Unreadable extends Exception {
        Unreadable(String message) {
            super(message);
        }
    }

    static Pom read(Path file) throws IOException, Unreadable {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new Unreadable(file.getFileName() + " is missing or is a link");
        }
        if (Files.size(file) > MAX_BYTES) {
            throw new Unreadable(file.getFileName() + " is larger than " + MAX_BYTES / 1024 / 1024 + " MB");
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return parse(in);
        }
    }

    public static Pom parse(InputStream in) throws Unreadable {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        Builder pom = new Builder();
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(in);
            try {
                Deque<String> path = new ArrayDeque<>();
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        path.addLast(reader.getLocalName());
                        String where = String.join("/", path);
                        if (isLeaf(where)) {
                            pom.leaf(where, reader.getElementText().strip());
                            path.removeLast();
                        } else {
                            pom.open(where);
                        }
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        pom.close(String.join("/", path));
                        path.removeLast();
                    }
                }
            } finally {
                reader.close();
            }
        } catch (XMLStreamException e) {
            throw new Unreadable("Not valid XML: " + e.getMessage());
        }
        return pom.build();
    }

    /** Resolves {@code ${name}} from this file's properties and a few project values. */
    @Nullable String resolve(@Nullable String value) {
        if (value == null) {
            return null;
        }
        String result = value;
        for (int depth = 0; depth < 5; depth++) {
            Matcher matcher = REFERENCE.matcher(result);
            if (!matcher.find()) {
                return result;
            }
            String replacement = properties.get(matcher.group(1));
            if (replacement == null && "project.parent.version".equals(matcher.group(1)) && parent != null) {
                replacement = parent.version();
            }
            if (replacement == null) {
                return null;
            }
            result = matcher.replaceFirst(Matcher.quoteReplacement(replacement));
        }
        return REFERENCE.matcher(result).find() ? null : result;
    }

    private static boolean isLeaf(String where) {
        return where.equals("project/packaging")
                || where.matches("project/parent/(groupId|artifactId|version)")
                || where.matches("project/properties/[^/]+")
                || where.equals("project/modules/module")
                || where.matches("project/dependencies/dependency/(groupId|artifactId|version|scope|type)")
                || where.matches("project/dependencyManagement/dependencies/dependency/(groupId|artifactId|version|scope|type)")
                || where.matches("project/build/plugins/plugin/(groupId|artifactId|version)");
    }

    private static final class Builder {
        private final Map<String, String> parent = new HashMap<>();
        private final Map<String, String> properties = new HashMap<>();
        private final List<Coordinates> dependencies = new ArrayList<>();
        private final List<Coordinates> managed = new ArrayList<>();
        private final List<Coordinates> plugins = new ArrayList<>();
        private final List<String> modules = new ArrayList<>();
        private final Map<String, String> current = new HashMap<>();
        private String packaging = "jar";

        void open(String where) {
            if (where.endsWith("/dependency") || where.endsWith("/plugin")) {
                current.clear();
            }
        }

        void leaf(String where, String text) {
            String name = where.substring(where.lastIndexOf('/') + 1);
            if (where.equals("project/packaging")) {
                packaging = text;
            } else if (where.startsWith("project/parent/")) {
                parent.put(name, text);
            } else if (where.startsWith("project/properties/")) {
                properties.put(name, text);
            } else if (where.equals("project/modules/module")) {
                modules.add(text);
            } else {
                current.put(name, text);
            }
        }

        void close(String where) {
            switch (where) {
                case "project/dependencies/dependency" -> add(dependencies, null);
                case "project/dependencyManagement/dependencies/dependency" -> add(managed, null);
                case "project/build/plugins/plugin" -> add(plugins, "org.apache.maven.plugins");
                default -> {
                }
            }
        }

        private void add(List<Coordinates> list, @Nullable String defaultGroup) {
            String group = current.getOrDefault("groupId", defaultGroup);
            String artifact = current.get("artifactId");
            if (group != null && artifact != null) {
                list.add(new Coordinates(group, artifact, current.get("version"), current.get("scope"), current.get("type")));
            }
            current.clear();
        }

        Pom build() {
            Coordinates parentCoordinates = parent.containsKey("groupId") && parent.containsKey("artifactId")
                    ? new Coordinates(parent.get("groupId"), parent.get("artifactId"), parent.get("version"), null, null)
                    : null;
            return new Pom(parentCoordinates, packaging, Map.copyOf(properties), List.copyOf(dependencies),
                    List.copyOf(managed), List.copyOf(plugins), List.copyOf(modules));
        }
    }
}
