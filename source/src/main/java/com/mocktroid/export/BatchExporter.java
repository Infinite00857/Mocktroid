package com.mocktroid.export;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.mocktroid.format.pack.PackAsset;
import com.mocktroid.format.pack.PackCatalog;
import com.mocktroid.library.PakAssetRef;
import com.mocktroid.model.AssetEntry;

/**
 * Pulls many assets out of the paks at once, either as raw data (the asset's bytes
 * decompressed, exactly as the game reads them, e.g. {@code name.csmp}) or with sounds
 * converted to WAV / FLAC / OGG / MP3. Other types are always saved raw.
 * <p>
 * No UI here: {@code BatchExportDialog} drives it from a background thread.
 */
public final class BatchExporter {

    private BatchExporter() {}

    /** One asset to export; {@code name} is what its file is called (before the extension). */
    public record Item(Path pakFile, PackAsset asset, String name) {}

    /**
     * @param soundFormat null saves sounds raw too
     * @param byPak       a subfolder per pak (keeps each pak's copy of shared assets)
     * @param byType      a subfolder per asset type (CSMP, TXTR, ...)
     * @param manifest    also writes manifest.tsv (file, type, GUID, name, pak, size)
     */
    public record Options(Path outDir, MediaExporter.SoundFormat soundFormat,
                          boolean byPak, boolean byType, boolean manifest) {}

    @FunctionalInterface
    public interface Progress {
        void update(int done, int total, String current);
    }

    public record Result(int written, int duplicatesSkipped, int failed, List<String> errors, boolean cancelled) {}

    /** The assets behind browse entries (entries not loaded from a pak are skipped). */
    public static List<Item> itemsFromEntries(List<AssetEntry> entries) {
        List<Item> out = new ArrayList<>(entries.size());
        for (AssetEntry e : entries) {
            if (e.sourceRef() instanceof PakAssetRef ref) {
                out.add(new Item(ref.pakFile(), ref.asset(), e.displayName()));
            }
        }
        return out;
    }

    /** Every asset in these paks, including types the app has no tab for.
     *  {@code nameOf} gives a readable name for a GUID (null to use the pak's own name or the GUID). */
    public static List<Item> itemsFromPaks(List<Path> paks, Function<UUID, String> nameOf) {
        List<Item> out = new ArrayList<>();
        for (Path pak : paks) {
            List<PackAsset> assets;
            try {
                assets = PackCatalog.scan(pak);
            } catch (Exception e) {
                continue; // unreadable pak; the browser skips these too
            }
            for (PackAsset a : assets) {
                String name = nameOf == null ? null : nameOf.apply(a.assetId());
                out.add(new Item(pak, a, name != null ? name : a.displayName()));
            }
        }
        return out;
    }

    /** Runs the export. Blocks until done or {@code cancelled} returns true. */
    public static Result run(List<Item> items, Options options, Progress progress, BooleanSupplier cancelled)
            throws IOException {
        Files.createDirectories(options.outDir());
        List<Job> jobs = plan(items, options);
        int duplicates = items.size() - jobs.size();

        AtomicInteger done = new AtomicInteger();
        AtomicInteger written = new AtomicInteger();
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        // Sound conversion runs vgmstream/ffmpeg per file, so it's worth a few threads.
        int threads = options.soundFormat() == null ? 2 : Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "batch-export");
            t.setDaemon(true);
            return t;
        });
        try {
            for (Job job : jobs) {
                pool.execute(() -> {
                    if (cancelled.getAsBoolean()) {
                        return;
                    }
                    try {
                        exportOne(job, options);
                        written.incrementAndGet();
                    } catch (Throwable e) { // any failure counts against this file only
                        job.failed = true;
                        errors.add(job.item.name() + " (" + job.item.asset().assetId() + "): " + e.getMessage());
                    }
                    progress.update(done.incrementAndGet(), jobs.size(), job.item.name());
                });
            }
            pool.shutdown();
            while (!pool.awaitTermination(200, TimeUnit.MILLISECONDS)) {
                if (cancelled.getAsBoolean()) {
                    pool.shutdownNow();
                }
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }

        if (options.manifest()) {
            writeManifest(jobs, options.outDir());
        }
        if (!errors.isEmpty()) {
            Files.write(options.outDir().resolve("export-errors.txt"), errors, StandardCharsets.UTF_8);
        }
        return new Result(written.get(), duplicates, errors.size(), List.copyOf(errors), cancelled.getAsBoolean());
    }

    private static final class Job {
        final Item item;
        final Path target;
        final boolean convertSound;
        volatile boolean failed;

        Job(Item item, Path target, boolean convertSound) {
            this.item = item;
            this.target = target;
            this.convertSound = convertSound;
        }
    }

    /** Picks every output path up front (so parallel workers never race on names) and
     *  drops repeat copies of the same asset. */
    private static List<Job> plan(List<Item> items, Options options) {
        Set<String> seenAssets = new HashSet<>();
        Set<String> usedPaths = new HashSet<>();
        List<Job> jobs = new ArrayList<>(items.size());
        for (Item item : items) {
            PackAsset a = item.asset();
            String assetKey = (options.byPak() ? item.pakFile().toString() + "|" : "") + a.assetId();
            if (!seenAssets.add(assetKey)) {
                continue;
            }
            String type = typeTag(a);
            boolean convert = options.soundFormat() != null && type.equals("CSMP");
            String ext = convert ? options.soundFormat().extension : type.toLowerCase(Locale.ROOT);

            Path dir = options.outDir();
            if (options.byPak()) {
                dir = dir.resolve(sanitize(stripExtension(item.pakFile().getFileName().toString()), "pak"));
            }
            if (options.byType()) {
                dir = dir.resolve(type);
            }
            String base = sanitize(item.name(), a.assetId().toString());
            String guid = a.assetId().toString();
            Path target = dir.resolve(base + "." + ext);
            if (!usedPaths.add(key(target))) {
                target = dir.resolve(base + " [" + guid.substring(0, 8) + "]." + ext);
                if (!usedPaths.add(key(target))) {
                    target = dir.resolve(base + " [" + guid + "]." + ext);
                    usedPaths.add(key(target));
                }
            }
            jobs.add(new Job(item, target, convert));
        }
        return jobs;
    }

    private static void exportOne(Job job, Options options) throws IOException, InterruptedException {
        Files.createDirectories(job.target.getParent());
        byte[] data;
        try (RandomAccessFile raf = new RandomAccessFile(job.item.pakFile().toFile(), "r")) {
            data = PackCatalog.extractDecompressed(raf, job.item.asset());
        }
        if (job.convertSound) {
            MediaExporter.exportSound(data, 1.0, job.target, options.soundFormat());
        } else {
            Files.write(job.target, data);
        }
    }

    private static void writeManifest(List<Job> jobs, Path outDir) throws IOException {
        List<String> lines = new ArrayList<>(jobs.size() + 1);
        lines.add("file\ttype\tguid\tname\tpak\tsize");
        for (Job job : jobs) {
            if (job.failed || !Files.exists(job.target)) {
                continue;
            }
            PackAsset a = job.item.asset();
            lines.add(String.join("\t",
                outDir.relativize(job.target).toString().replace('\\', '/'),
                typeTag(a),
                a.assetId().toString(),
                job.item.name().replace('\t', ' '),
                job.item.pakFile().getFileName().toString(),
                String.valueOf(a.decompressedSize())));
        }
        Files.write(outDir.resolve("manifest.tsv"), lines, StandardCharsets.UTF_8);
    }

    /** The asset's FourCC as a safe folder/extension name, e.g. "CSMP". */
    public static String typeTag(PackAsset a) {
        String t = a.assetType().toString().replaceAll("[^A-Za-z0-9]", "").trim();
        return t.isEmpty() ? "DATA" : t.toUpperCase(Locale.ROOT);
    }

    /** A file name for one asset's raw data, e.g. "Samus_Jump.csmp". */
    public static String rawFileName(String name, PackAsset a) {
        return sanitize(name, a.assetId().toString()) + "." + typeTag(a).toLowerCase(Locale.ROOT);
    }

    /** Makes {@code name} safe as a file name on Windows, macOS and Linux. */
    static String sanitize(String name, String fallback) {
        String s = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").strip();
        s = s.replaceAll("[. ]+$", ""); // Windows drops trailing dots/spaces
        if (s.length() > 150) {
            s = s.substring(0, 150).strip();
        }
        return s.isEmpty() ? fallback : s;
    }

    private static String stripExtension(String file) {
        int dot = file.lastIndexOf('.');
        return dot > 0 ? file.substring(0, dot) : file;
    }

    /** Case-insensitive path key: two names differing only by case clash on Windows/macOS. */
    private static String key(Path p) {
        return p.toString().toLowerCase(Locale.ROOT);
    }
}
