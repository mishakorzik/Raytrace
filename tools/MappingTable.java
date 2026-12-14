import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// Builds the name table Raytrace uses on Minecraft 1.18 - 1.21.11, where Fabric runs the game under intermediary names.
//
// The game is obfuscated up to 1.21.11 (from 26.1 on it ships with its real names, and no table is needed). For each of those
// versions this joins Mojang's server mappings (real name -> obfuscated) with Fabric's intermediary (obfuscated -> intermediary)
// and keeps only the classes Raytrace reaches reflectively. One line per name, with the versions it holds for as a bit mask.
//
//   java MappingTable.java build <cacheDir> <out.gz> <classes.txt>
//   java MappingTable.java query <cacheDir> <mojang.Class> [member]
//
// <cacheDir>/<version>/ holds server.txt (Mojang server mappings) and intermediary.jar (net.fabricmc:intermediary:<version>:v2).
public final class MappingTable {

    // Every obfuscated Minecraft version Fabric supports from 1.18 on, oldest first: bit i of a mask is VERSIONS[i].
    static final String[] VERSIONS = {"1.18", "1.18.1", "1.18.2", "1.19", "1.19.1", "1.19.2", "1.19.3", "1.19.4", "1.20", "1.20.1", "1.20.2", "1.20.3", "1.20.4", "1.20.5", "1.20.6", "1.21", "1.21.1", "1.21.2", "1.21.3", "1.21.4", "1.21.5", "1.21.6", "1.21.7", "1.21.8", "1.21.9", "1.21.10", "1.21.11"};

    record Member(String name, String descriptor, String obf) {}

    static final class ClassInfo {
        final String named;
        final String obf;
        final List<Member> fields = new ArrayList<>();
        final List<Member> methods = new ArrayList<>();

        ClassInfo(String named, String obf) {
            this.named = named;
            this.obf = obf;
        }
    }

    // One version's joined names: Mojang name -> intermediary name, for classes, fields and methods.
    static final class Joined {
        final Map<String, String> classes = new LinkedHashMap<>();
        // owner (Mojang, dotted) -> "f name" / "m name desc" -> intermediary
        final Map<String, Map<String, String>> members = new LinkedHashMap<>();
        // class (Mojang, dotted) -> its superclass and interfaces (Mojang, dotted), read from the server jar
        final Map<String, List<String>> parents = new HashMap<>();
    }

    // The superclass and interfaces of every class in the server jar (obfuscated, slashed names), from the class files themselves.
    // 1.18+ server jars are bundlers: the game is the jar inside META-INF/versions/.
    static Map<String, List<String>> readHierarchy(Path serverJar) throws IOException {
        Map<String, List<String>> result = new HashMap<>();
        try (ZipFile zip = new ZipFile(serverJar.toFile())) {
            ZipEntry inner = null;
            for (java.util.Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                if (entry.getName().startsWith("META-INF/versions/") && entry.getName().endsWith(".jar")) {
                    inner = entry;
                }
            }
            if (inner == null) {
                for (java.util.Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements(); ) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.getName().endsWith(".class")) {
                        readClass(zip.getInputStream(entry).readAllBytes(), result);
                    }
                }
                return result;
            }
            try (java.util.zip.ZipInputStream game = new java.util.zip.ZipInputStream(zip.getInputStream(inner))) {
                ZipEntry entry;
                while ((entry = game.getNextEntry()) != null) {
                    if (entry.getName().endsWith(".class")) {
                        readClass(game.readAllBytes(), result);
                    }
                }
            }
        }
        return result;
    }

    // Reads this_class, super_class and interfaces of one class file.
    static void readClass(byte[] bytes, Map<String, List<String>> into) {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
        if (buffer.getInt() != 0xCAFEBABE) {
            return;
        }
        buffer.getShort();
        buffer.getShort();
        int count = buffer.getShort() & 0xFFFF;
        String[] utf8 = new String[count];
        int[] classIndex = new int[count];
        for (int i = 1; i < count; i++) {
            int tag = buffer.get() & 0xFF;
            switch (tag) {
                case 1 -> {
                    int length = buffer.getShort() & 0xFFFF;
                    byte[] text = new byte[length];
                    buffer.get(text);
                    utf8[i] = new String(text, StandardCharsets.UTF_8);
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> buffer.getInt();
                case 5, 6 -> {
                    buffer.getLong();
                    i++;
                }
                case 7 -> classIndex[i] = buffer.getShort() & 0xFFFF;
                case 8, 16, 19, 20 -> buffer.getShort();
                case 15 -> {
                    buffer.get();
                    buffer.getShort();
                }
                default -> {
                    return;
                }
            }
        }
        buffer.getShort();
        String self = utf8[classIndex[buffer.getShort() & 0xFFFF]];
        int superIndex = buffer.getShort() & 0xFFFF;
        List<String> parents = new ArrayList<>();
        if (superIndex != 0) {
            parents.add(utf8[classIndex[superIndex]]);
        }
        int interfaces = buffer.getShort() & 0xFFFF;
        for (int i = 0; i < interfaces; i++) {
            parents.add(utf8[classIndex[buffer.getShort() & 0xFFFF]]);
        }
        into.put(self, parents);
    }

    private static final Pattern CLASS_LINE = Pattern.compile("^(\\S+) -> (\\S+):$");
    private static final Pattern METHOD_LINE = Pattern.compile("^\\s+(?:\\d+:\\d+:)?(\\S+) ([^\\s(]+)\\(([^)]*)\\)(?::\\d+(?::\\d+)?)? -> (\\S+)$");
    private static final Pattern FIELD_LINE = Pattern.compile("^\\s+(\\S+) ([^\\s(]+) -> (\\S+)$");

    public static void main(String[] args) throws IOException {
        if (args.length >= 4 && args[0].equals("build")) {
            build(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
        } else if (args.length >= 3 && args[0].equals("query")) {
            List<String[]> single = new ArrayList<>();
            single.add(new String[]{args[2], args.length > 3 ? args[3] : null});
            query(Path.of(args[1]), single);
        } else if (args.length >= 3 && args[0].equals("queries")) {
            // One "mojang.Class [member]" per line of the file; every version is read once for all of them.
            List<String[]> queries = new ArrayList<>();
            for (String line : Files.readAllLines(Path.of(args[2]), StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                    String[] parts = trimmed.split("\\s+");
                    queries.add(new String[]{parts[0], parts.length > 1 ? parts[1] : null});
                }
            }
            query(Path.of(args[1]), queries);
        } else {
            System.err.println("usage: build <cacheDir> <out.gz> <classes.txt> | query <cacheDir> <mojang.Class> [member]");
            System.exit(2);
        }
    }

    static Map<String, ClassInfo> readMojang(Path file) throws IOException {
        Map<String, ClassInfo> classes = new LinkedHashMap<>();
        ClassInfo current = null;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("#") || line.isBlank()) {
                    continue;
                }
                if (!line.startsWith(" ")) {
                    Matcher m = CLASS_LINE.matcher(line);
                    if (m.matches()) {
                        current = new ClassInfo(m.group(1), m.group(2));
                        classes.put(current.named, current);
                    }
                    continue;
                }
                if (current == null) {
                    continue;
                }
                Matcher method = METHOD_LINE.matcher(line);
                if (method.matches()) {
                    current.methods.add(new Member(method.group(2), "(" + method.group(3) + ")" + method.group(1), method.group(4)));
                    continue;
                }
                Matcher field = FIELD_LINE.matcher(line);
                if (field.matches()) {
                    current.fields.add(new Member(field.group(2), field.group(1), field.group(3)));
                }
            }
        }
        return classes;
    }

    // official -> intermediary, keyed "c obf", "f owner name desc", "m owner name desc" (obfuscated names, slashed).
    static Map<String, String> readIntermediary(Path jar) throws IOException {
        Map<String, String> result = new HashMap<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("mappings/mappings.tiny");
            try (InputStream in = zip.getInputStream(entry); BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String header = reader.readLine();
                if (header == null || !header.startsWith("tiny\t2\t0\tofficial\tintermediary")) {
                    throw new IOException("unexpected intermediary header in " + jar + ": " + header);
                }
                String owner = null;
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] parts = line.split("\t", -1);
                    if (line.startsWith("c\t")) {
                        owner = parts[1];
                        result.put("c " + owner, parts[2]);
                    } else if (owner != null && line.startsWith("\tf\t")) {
                        result.put("f " + owner + " " + parts[3] + " " + parts[2], parts[4]);
                    } else if (owner != null && line.startsWith("\tm\t")) {
                        result.put("m " + owner + " " + parts[3] + " " + parts[2], parts[4]);
                    }
                }
            }
        }
        return result;
    }

    // A Java type as written in Mojang's mappings, as a descriptor, with class names translated by the given map (or kept).
    static String descriptor(String type, Map<String, String> classMap) {
        int dims = 0;
        while (type.endsWith("[]")) {
            dims++;
            type = type.substring(0, type.length() - 2);
        }
        String base = switch (type) {
            case "int" -> "I";
            case "long" -> "J";
            case "boolean" -> "Z";
            case "double" -> "D";
            case "float" -> "F";
            case "byte" -> "B";
            case "short" -> "S";
            case "char" -> "C";
            case "void" -> "V";
            default -> "L" + (classMap == null ? type : classMap.getOrDefault(type, type)).replace('.', '/') + ";";
        };
        return "[".repeat(dims) + base;
    }

    // "(int,java.lang.String)void" -> "(ILjava/lang/String;)V"
    static String methodDescriptor(String mojang, Map<String, String> classMap) {
        int close = mojang.indexOf(')');
        String params = mojang.substring(1, close);
        String ret = mojang.substring(close + 1);
        StringBuilder out = new StringBuilder("(");
        if (!params.isEmpty()) {
            for (String param : params.split(",")) {
                out.append(descriptor(param, classMap));
            }
        }
        return out.append(')').append(descriptor(ret, classMap)).toString();
    }

    static Joined join(Path versionDir) throws IOException {
        Map<String, ClassInfo> mojang = readMojang(versionDir.resolve("server.txt"));
        Map<String, String> intermediary = readIntermediary(versionDir.resolve("intermediary.jar"));
        Map<String, String> namedToObf = new HashMap<>();
        for (ClassInfo info : mojang.values()) {
            namedToObf.put(info.named, info.obf);
        }
        Joined joined = new Joined();
        for (ClassInfo info : mojang.values()) {
            String obfSlashed = info.obf.replace('.', '/');
            String intClass = intermediary.get("c " + obfSlashed);
            if (intClass == null) {
                // Not obfuscated (a class that keeps its own name): it runs under that name.
                intClass = obfSlashed;
            }
            joined.classes.put(info.named, intClass.replace('/', '.'));
            Map<String, String> members = new LinkedHashMap<>();
            for (Member field : info.fields) {
                String obfDesc = descriptor(field.descriptor(), namedToObf);
                String intName = intermediary.get("f " + obfSlashed + " " + field.obf() + " " + obfDesc);
                if (intName != null && !intName.equals(field.name())) {
                    members.put("f " + field.name(), intName);
                }
            }
            for (Member method : info.methods) {
                if (method.name().startsWith("lambda$") || method.name().equals("<init>") || method.name().equals("<clinit>")) {
                    continue;
                }
                String obfDesc = methodDescriptor(method.descriptor(), namedToObf);
                String intName = intermediary.get("m " + obfSlashed + " " + method.obf() + " " + obfDesc);
                if (intName != null && !intName.equals(method.name())) {
                    String namedDesc = methodDescriptor(method.descriptor(), null);
                    members.put("m " + method.name() + " " + namedDesc.substring(0, namedDesc.indexOf(')') + 1), intName);
                }
            }
            if (!members.isEmpty()) {
                joined.members.put(info.named, members);
            }
        }
        Path serverJar = versionDir.resolve("server.jar");
        if (Files.exists(serverJar)) {
            Map<String, String> obfToNamed = new HashMap<>();
            for (ClassInfo info : mojang.values()) {
                obfToNamed.put(info.obf.replace('.', '/'), info.named);
            }
            for (Map.Entry<String, List<String>> entry : readHierarchy(serverJar).entrySet()) {
                String named = obfToNamed.getOrDefault(entry.getKey(), entry.getKey().replace('/', '.'));
                List<String> parents = new ArrayList<>();
                for (String parent : entry.getValue()) {
                    parents.add(obfToNamed.getOrDefault(parent, parent.replace('/', '.')));
                }
                joined.parents.put(named, parents);
            }
        }
        return joined;
    }

    // The kept classes of one version plus every superclass and interface of them, so a member a kept class inherits is found
    // where it is declared.
    static java.util.Set<String> keptWithAncestors(Joined joined, List<String> filter) {
        java.util.Set<String> kept = new java.util.HashSet<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        for (String name : joined.classes.keySet()) {
            if (kept(name, filter)) {
                queue.add(name);
            }
        }
        while (!queue.isEmpty()) {
            String name = queue.poll();
            if (!kept.add(name)) {
                continue;
            }
            for (String parent : joined.parents.getOrDefault(name, List.of())) {
                if (joined.classes.containsKey(parent)) {
                    queue.add(parent);
                }
            }
        }
        return kept;
    }

    // The classes to keep: a line "pkg.prefix." keeps a package and everything under it; "pkg.Class" one class and its nested classes.
    static List<String> readFilter(Path file) throws IOException {
        List<String> prefixes = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                prefixes.add(trimmed);
            }
        }
        return prefixes;
    }

    static boolean kept(String className, List<String> filter) {
        for (String prefix : filter) {
            if (prefix.endsWith(".*")) {
                // The classes of one package, not of its sub-packages.
                String pkg = prefix.substring(0, prefix.length() - 1);
                if (className.startsWith(pkg) && className.indexOf('.', pkg.length()) < 0) {
                    return true;
                }
            } else if (prefix.endsWith(".") ? className.startsWith(prefix) : (className.equals(prefix) || className.startsWith(prefix + "$"))) {
                return true;
            }
        }
        return false;
    }

    static void build(Path cache, Path out, Path filterFile) throws IOException {
        List<String> filter = readFilter(filterFile);
        // Mojang class -> intermediary -> mask, and Mojang class -> member key -> intermediary -> mask.
        Map<String, Map<String, Integer>> classes = new TreeMap<>();
        Map<String, Map<String, Map<String, Integer>>> members = new TreeMap<>();
        for (int v = 0; v < VERSIONS.length; v++) {
            Joined joined = join(cache.resolve(VERSIONS[v]));
            if (joined.parents.isEmpty()) {
                throw new IOException("no class hierarchy for " + VERSIONS[v] + ": its server.jar is missing");
            }
            java.util.Set<String> keep = keptWithAncestors(joined, filter);
            int bit = 1 << v;
            for (Map.Entry<String, String> entry : joined.classes.entrySet()) {
                if (!keep.contains(entry.getKey())) {
                    continue;
                }
                classes.computeIfAbsent(entry.getKey(), k -> new TreeMap<>()).merge(entry.getValue(), bit, (a, b) -> a | b);
            }
            for (Map.Entry<String, Map<String, String>> owner : joined.members.entrySet()) {
                if (!keep.contains(owner.getKey())) {
                    continue;
                }
                Map<String, Map<String, Integer>> perOwner = members.computeIfAbsent(owner.getKey(), k -> new TreeMap<>());
                for (Map.Entry<String, String> member : owner.getValue().entrySet()) {
                    perOwner.computeIfAbsent(member.getKey(), k -> new TreeMap<>()).merge(member.getValue(), bit, (a, b) -> a | b);
                }
            }
            System.err.println("joined " + VERSIONS[v]);
        }
        int all = (1 << VERSIONS.length) - 1;
        int lines = 0;
        Files.createDirectories(out.toAbsolutePath().getParent());
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(out)), StandardCharsets.UTF_8))) {
            writer.write("raytrace-names 1");
            for (String version : VERSIONS) {
                writer.write(' ');
                writer.write(version);
            }
            writer.write('\n');
            for (Map.Entry<String, Map<String, Integer>> entry : classes.entrySet()) {
                // C <mojang>, then = <runtime> [mask] per distinct runtime name, then the members.
                writer.write("C " + entry.getKey() + "\n");
                lines++;
                for (Map.Entry<String, Integer> runtime : entry.getValue().entrySet()) {
                    writer.write("= " + runtime.getKey() + mask(runtime.getValue(), all) + "\n");
                    lines++;
                }
                Map<String, Map<String, Integer>> perOwner = members.get(entry.getKey());
                if (perOwner == null) {
                    continue;
                }
                for (Map.Entry<String, Map<String, Integer>> member : perOwner.entrySet()) {
                    for (Map.Entry<String, Integer> runtime : member.getValue().entrySet()) {
                        writer.write(member.getKey() + " " + runtime.getKey() + mask(runtime.getValue(), all) + "\n");
                        lines++;
                    }
                }
            }
        }
        System.err.println("wrote " + classes.size() + " classes, " + lines + " lines, " + Files.size(out) + " bytes to " + out);
    }

    private static String mask(int value, int all) {
        return value == all ? "" : " " + Integer.toHexString(value);
    }

    static void query(Path cache, List<String[]> queries) throws IOException {
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (int v = 0; v < VERSIONS.length; v++) {
            Map<String, ClassInfo> mojang = readMojang(cache.resolve(VERSIONS[v]).resolve("server.txt"));
            for (String[] query : queries) {
                String className = query[0];
                String member = query[1];
                for (ClassInfo info : mojang.values()) {
                    if (!info.named.equals(className) && !(className.endsWith("*") && info.named.startsWith(className.substring(0, className.length() - 1)))) {
                        continue;
                    }
                    seen.merge("class " + info.named, 1 << v, (a, b) -> a | b);
                    for (Member f : info.fields) {
                        if (matches(f.name(), member)) {
                            seen.merge(info.named + " field " + f.descriptor() + " " + f.name(), 1 << v, (a, b) -> a | b);
                        }
                    }
                    for (Member m : info.methods) {
                        if (m.name().startsWith("lambda$")) {
                            continue;
                        }
                        if (matches(m.name(), member)) {
                            seen.merge(info.named + " method " + m.name() + m.descriptor(), 1 << v, (a, b) -> a | b);
                        }
                    }
                }
            }
        }
        for (Map.Entry<String, Integer> entry : seen.entrySet()) {
            System.out.println(range(entry.getValue()) + "  " + entry.getKey());
        }
    }

    static boolean matches(String name, String member) {
        return member == null || (member.startsWith("=") ? name.equals(member.substring(1)) : name.contains(member));
    }

    // A mask as version ranges, e.g. "1.18-1.20.4,1.21".
    static String range(int mask) {
        StringBuilder out = new StringBuilder();
        int v = 0;
        while (v < VERSIONS.length) {
            if ((mask & (1 << v)) == 0) {
                v++;
                continue;
            }
            int start = v;
            while (v + 1 < VERSIONS.length && (mask & (1 << (v + 1))) != 0) {
                v++;
            }
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(VERSIONS[start]);
            if (v > start) {
                out.append('-').append(VERSIONS[v]);
            }
            v++;
        }
        String text = out.toString();
        return String.format("%-28s", text.equals(VERSIONS[0] + "-" + VERSIONS[VERSIONS.length - 1]) ? "all" : text);
    }
}
