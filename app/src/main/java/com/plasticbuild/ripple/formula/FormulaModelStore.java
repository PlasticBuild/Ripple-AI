package com.plasticbuild.ripple.formula;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Explicit optional install. Immutable published pack; a lease holds the cross-process store lock. */
public final class FormulaModelStore {
    public enum InstallPhase { DOWNLOADING, VERIFYING, INSTALLED }
    public interface Progress { void bytes(long received, long total); default void phase(InstallPhase phase) { } }
    public interface Download extends Closeable { InputStream input(); long contentLength(); }
    public interface Downloader { Download open(FormulaModelPack.FilePin file, FormulaCancellation cancellation) throws IOException; }
    private final Path base, installed;
    private final List<FormulaModelPack.FilePin> pins;

    public FormulaModelStore(Path trustedNoBackupDirectory) throws IOException {
        this(trustedNoBackupDirectory, FormulaModelPack.FILES);
    }
    FormulaModelStore(Path trustedNoBackupDirectory, List<FormulaModelPack.FilePin> pins) throws IOException {
        Path trusted = trustedNoBackupDirectory.toRealPath(); // Normalize only the Android-owned base alias.
        base = trusted.resolve("formula-mfr15");
        if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(base);
        requireDirectory(base);
        installed = base.resolve(FormulaModelPack.REVISION);
        this.pins = new ArrayList<>(pins);
    }
    public static final class PackLease implements AutoCloseable {
        private final Path directory;
        private final FileChannel channel;
        private final FileLock lock;
        private boolean closed;
        private PackLease(Path directory, FileChannel channel, FileLock lock) { this.directory=directory; this.channel=channel; this.lock=lock; }
        public Path file(String name) {
            if (closed || !(name.equals("encoder_model.onnx") || name.equals("decoder_model.onnx") || name.equals("tokenizer.json")))
                throw new IllegalStateException("Closed or unknown formula file");
            return directory.resolve(name);
        }
        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed=true;
            try { lock.release(); } finally { channel.close(); }
        }
    }
    private PackLease lock() throws IOException {
        requireDirectory(base);
        Path file=base.resolve("pack.lock");
        FileChannel channel=FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock=channel.tryLock();
            if (lock==null) throw new FormulaFailure(FormulaFailure.Code.BUSY);
            return new PackLease(installed,channel,lock);
        } catch (OverlappingFileLockException busy) { channel.close(); throw new FormulaFailure(FormulaFailure.Code.BUSY,busy); }
        catch (IOException | RuntimeException failure) { channel.close(); throw failure; }
    }
    public PackLease acquireVerified(FormulaCancellation cancellation) throws IOException {
        PackLease lease=lock();
        try { verify(installed,cancellation); return lease; }
        catch (IOException | RuntimeException failure) { lease.close(); throw failure; }
    }
    /** Run off Main: this checks full current file SHA256, not a remembered marker. */
    public boolean isInstalled(FormulaCancellation cancellation) throws IOException {
        if (!Files.exists(installed,LinkOption.NOFOLLOW_LINKS)) return false;
        try (PackLease ignored=acquireVerified(cancellation)) { return true; }
    }
    public void install(Downloader downloader, FormulaCancellation cancellation, Progress progress) throws IOException {
        try (PackLease ignored=lock()) {
            cancellation.check();
            if (Files.exists(installed,LinkOption.NOFOLLOW_LINKS)) { verify(installed,cancellation); return; }
            progress.phase(InstallPhase.DOWNLOADING);
            long total=0; for(FormulaModelPack.FilePin pin:pins)total=Math.addExact(total,pin.bytes);
            if (base.toFile().getUsableSpace()<total+32L*1024*1024) throw new FormulaFailure(FormulaFailure.Code.STORAGE);
            Path stage=base.resolve(".download-"+UUID.randomUUID()); Files.createDirectory(stage);
            boolean published=false;
            try {
                long received=0;
                for (FormulaModelPack.FilePin pin:pins) {
                    cancellation.check(); Path target=stage.resolve(pin.name);
                    MessageDigest digest=sha(); long count=0;
                    try (Download download=downloader.open(pin,cancellation);
                         FileChannel channel=FileChannel.open(target,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
                         java.io.OutputStream output=java.nio.channels.Channels.newOutputStream(channel)) {
                        if(download.contentLength()>=0 && download.contentLength()!=pin.bytes)throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
                        byte[] buffer=new byte[64*1024];
                        try {
                            InputStream input=download.input();
                            while(true){
                                cancellation.check(); int length=input.read(buffer); if(length<0)break;
                                if(length==0)continue;
                                count+=length;if(count>pin.bytes)throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
                                digest.update(buffer,0,length);output.write(buffer,0,length);progress.bytes(received+count,total);
                            }
                        } finally { java.util.Arrays.fill(buffer,(byte)0); }
                        output.flush();channel.force(true);
                    }
                    if(count!=pin.bytes || !hex(digest.digest()).equals(pin.sha256))throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
                    received+=count;
                }
                Files.write(stage.resolve("installed.json"),receipt(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
                try(FileChannel marker=FileChannel.open(stage.resolve("installed.json"),StandardOpenOption.WRITE)){marker.force(true);}
                progress.phase(InstallPhase.VERIFYING);verify(stage,cancellation); cancellation.check();
                if(Files.exists(installed,LinkOption.NOFOLLOW_LINKS))throw new FormulaFailure(FormulaFailure.Code.BUSY);
                // All cooperating installers/readers/deleters hold pack.lock; same-directory rename publishes the complete set.
                Files.move(stage,installed,StandardCopyOption.ATOMIC_MOVE); published=true;progress.phase(InstallPhase.INSTALLED);
            } finally { if(!published)removeOwned(stage); }
        }
    }
    public void remove() throws IOException {
        try(PackLease ignored=lock()) { if(Files.exists(installed,LinkOption.NOFOLLOW_LINKS))removeOwned(installed); }
    }
    private void verify(Path directory,FormulaCancellation cancellation)throws IOException {
        if(!Files.exists(directory,LinkOption.NOFOLLOW_LINKS))throw new FormulaFailure(FormulaFailure.Code.NOT_INSTALLED);
        requireDirectory(directory); Set<String> expected=new HashSet<>();expected.add("installed.json");
        for(FormulaModelPack.FilePin pin:pins){
            cancellation.check();expected.add(pin.name);Path file=directory.resolve(pin.name);regular(file);
            if(Files.size(file)!=pin.bytes || !hash(file,cancellation).equals(pin.sha256))throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
        }
        try(DirectoryStream<Path> children=Files.newDirectoryStream(directory)){
            for(Path child:children)if(!expected.remove(child.getFileName().toString()))throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
        }
        if(!expected.isEmpty())throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
        Path marker=directory.resolve("installed.json");regular(marker);
        if(Files.size(marker)>4096 || !java.util.Arrays.equals(Files.readAllBytes(marker),receipt()))throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
    }
    private byte[] receipt()throws FormulaFailure {
        try{
            JSONArray files=new JSONArray();for(FormulaModelPack.FilePin pin:pins)files.put(new JSONObject().put("name",pin.name).put("bytes",pin.bytes).put("sha256",pin.sha256));
            return new JSONObject().put("schema",1).put("model",FormulaModelPack.ID).put("files",files).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }catch(Exception bad){throw new FormulaFailure(FormulaFailure.Code.INTEGRITY,bad);}
    }
    private void removeOwned(Path directory)throws IOException {
        requireDirectory(directory);Set<String> allowed=new HashSet<>();allowed.add("installed.json");for(FormulaModelPack.FilePin pin:pins)allowed.add(pin.name);
        try(DirectoryStream<Path> children=Files.newDirectoryStream(directory)){
            for(Path child:children){if(!allowed.contains(child.getFileName().toString()))throw new FormulaFailure(FormulaFailure.Code.STORAGE);regular(child);}
        }
        try(DirectoryStream<Path> children=Files.newDirectoryStream(directory)){for(Path child:children)Files.delete(child);}
        Files.delete(directory);
    }
    private static void requireDirectory(Path path)throws IOException {
        if(!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(path)||!path.equals(path.toRealPath()))throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
    }
    private static void regular(Path path)throws IOException {
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(path)||!path.equals(path.toRealPath()))throw new FormulaFailure(FormulaFailure.Code.INTEGRITY);
    }
    private static MessageDigest sha(){try{return MessageDigest.getInstance("SHA-256");}catch(Exception impossible){throw new AssertionError(impossible);}}
    static String hash(Path file,FormulaCancellation cancellation)throws IOException {
        MessageDigest digest=sha();byte[] buffer=new byte[64*1024];
        try(InputStream input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){
            while(true){cancellation.check();int n=input.read(buffer);if(n<0)break;if(n>0)digest.update(buffer,0,n);}
        }finally{java.util.Arrays.fill(buffer,(byte)0);}
        return hex(digest.digest());
    }
    private static String hex(byte[] bytes){StringBuilder text=new StringBuilder(64);for(byte b:bytes)text.append(String.format(java.util.Locale.ROOT,"%02x",b&255));return text.toString();}
}
