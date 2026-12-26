package dev.aiauto.displayd;

import android.content.Context;
import android.hardware.display.VirtualDisplay;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaFormat;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 功能用途：采集一块虚拟屏上应用的声音并编码为 Opus 包写给电脑，或在探针模式下只读取电平；两种系统接口都经固定的内部反射调用。
 *
 * 任一步失败都抛出带原因的 Protocol.Failure，
 * 不会换用另一条路线，也不会退回整机录音。
 */
// 本 APK 不安装，运行于 shell app_process；隐藏接口只在固定路径上反射，失败时报不可用，不改隐藏 API 策略。
@android.annotation.SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
final class AudioStream {
    /** 一个采集源：读 16 位双声道 48kHz PCM，关闭时释放系统对象。 */
    interface Source extends AutoCloseable {
        int read(byte[] buffer, int length) throws IOException;
        /** 该屏应用集合的最新值；只有虚拟设备音频需要据此改道，播放采集按固定 uid 建立，不处理。 */
        default void apps(Set<Integer> uids) throws Exception {}
        @Override void close();
    }

    private AudioStream() {}

    static AudioFormat pcmFormat() {
        return new AudioFormat.Builder().setSampleRate(AudioRules.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
    }

    /** 虚拟设备音频：该屏须建在虚拟设备上；系统把该屏应用的声音交给这里，不再从手机扬声器放出。 */
    static Source virtualDevice(Object device, VirtualDisplay display) throws Protocol.Failure {
        Object audioDevice = null;
        try {
            Class<?> callback = Class.forName("android.companion.virtual.audio.VirtualAudioDevice$AudioConfigurationChangeCallback");
            audioDevice = device.getClass().getMethod("createVirtualAudioDevice", VirtualDisplay.class,
                    java.util.concurrent.Executor.class, callback).invoke(device, display, null, null);
            Object capture = audioDevice.getClass().getMethod("startAudioCapture", AudioFormat.class).invoke(audioDevice, pcmFormat());
            Method read = capture.getClass().getMethod("read", byte[].class, int.class, int.class);
            capture.getClass().getMethod("startRecording").invoke(capture);
            Object owner = audioDevice;
            // 会话对象同时是系统回调改道列表的接收端；直接调用它的同名方法，与系统通知走完全相同的路径。
            var ongoing = audioDevice.getClass().getDeclaredField("mOngoingSession"); ongoing.setAccessible(true);
            Object session = ongoing.get(audioDevice);
            Method reroute = session.getClass().getMethod("onAppsNeedingAudioRoutingChanged", int[].class);
            AudioRouting routing = new AudioRouting(uids -> reroute.invoke(session,
                    (Object) uids.stream().mapToInt(Integer::intValue).sorted().toArray()));
            boolean[] closed = {false};
            return new Source() {
                // 与 close 互斥：关闭后再改道会留下无人注销的系统声音策略。
                @Override public void apps(Set<Integer> uids) throws Exception {
                    synchronized (closed) { if (!closed[0]) routing.update(uids); }
                }
                @Override public int read(byte[] buffer, int length) throws IOException {
                    try { return (Integer) read.invoke(capture, buffer, 0, length); }
                    catch (ReflectiveOperationException error) { throw new IOException("virtual audio read failed", error); }
                }
                @Override public void close() {
                    synchronized (closed) {
                        closed[0] = true;
                        try { capture.getClass().getMethod("stop").invoke(capture); } catch (Exception ignored) { /* 已停止。 */ }
                        try { owner.getClass().getMethod("close").invoke(owner); } catch (Exception ignored) { /* 已关闭。 */ }
                    }
                }
            };
        } catch (Throwable error) {
            if (audioDevice != null) {
                try { audioDevice.getClass().getMethod("close").invoke(audioDevice); } catch (Exception ignored) { /* 尽力释放。 */ }
            }
            throw unavailable(AudioRules.ROUTE_VIRTUAL_DEVICE, error);
        }
    }

    /**
     * 按应用 uid 建播放采集：只匹配这些 uid 的媒体播放，声音照常从手机放出（LOOP_BACK_RENDER）。
     * 不设置特权采集，应用声明不允许被采集时由系统排除。
     */
    static Source playbackCapture(Context context, Set<Integer> uids) throws Protocol.Failure {
        AudioRules.requireApps(uids);
        Object policy = null;
        AudioManager audio = null;
        try {
            Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Object ruleBuilder = ruleBuilderClass.getConstructor().newInstance();
            ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null));
            int matchUid = ruleClass.getField("RULE_MATCH_UID").getInt(null);
            for (int uid : uids) ruleBuilderClass.getMethod("addMixRule", int.class, Object.class).invoke(ruleBuilder, matchUid, uid);
            Object rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);
            Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Object mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
            mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, pcmFormat());
            mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, mixClass.getField("ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null));
            Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);
            Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Object policyBuilder = policyBuilderClass.getConstructor(Context.class).newInstance(context);
            policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix);
            policy = policyBuilderClass.getMethod("build").invoke(policyBuilder);
            audio = context.getSystemService(AudioManager.class);
            int status = (Integer) AudioManager.class.getMethod("registerAudioPolicy", policyClass).invoke(audio, policy);
            if (status != 0) throw new IllegalStateException("registerAudioPolicy returned " + status);
            AudioRecord record = (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass).invoke(policy, mix);
            record.startRecording();
            Object registered = policy;
            AudioManager manager = audio;
            return new Source() {
                @Override public int read(byte[] buffer, int length) { return record.read(buffer, 0, length); }
                @Override public void close() {
                    try { record.stop(); } catch (RuntimeException ignored) { /* 已停止。 */ }
                    record.release();
                    unregister(manager, registered);
                }
            };
        } catch (Throwable error) {
            if (policy != null && audio != null) unregister(audio, policy);
            throw unavailable(AudioRules.ROUTE_PLAYBACK_CAPTURE, error);
        }
    }

    private static void unregister(AudioManager audio, Object policy) {
        try { AudioManager.class.getMethod("unregisterAudioPolicy", policy.getClass()).invoke(audio, policy); }
        catch (Exception error) { System.err.println("audio policy unregister failed: " + error.getClass().getSimpleName()); }
    }

    private static Protocol.Failure unavailable(String route, Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        String reason = String.valueOf(error.getMessage()).replaceAll("[\\r\\n]", " ");
        return new Protocol.Failure("AUDIO_UNAVAILABLE", route + " capture unavailable on API " + android.os.Build.VERSION.SDK_INT
                + ": " + error.getClass().getSimpleName() + ": " + reason.substring(0, Math.min(400, reason.length())));
    }

    // 该屏没有应用被改道时读取立即返回 0；歇一个 Opus 包的时长，避免空转占满一个核。
    private static void idle() throws IOException {
        try { Thread.sleep(20); }
        catch (InterruptedException interrupted) { throw new IOException("capture interrupted", interrupted); }
    }

    /** 探针：读 seconds 秒，只返回读到的字节数与峰值，丢弃声音本身。 */
    static int[] probe(Source source, int seconds) throws IOException {
        byte[] buffer = new byte[3840];
        long until = android.os.SystemClock.uptimeMillis() + seconds * 1000L;
        int bytes = 0, peak = 0;
        while (android.os.SystemClock.uptimeMillis() < until) {
            int read = source.read(buffer, buffer.length);
            if (read < 0) throw new IOException("capture read returned " + read);
            if (read == 0) { idle(); continue; }
            bytes += read;
            peak = Math.max(peak, AudioRules.peak(buffer, read));
        }
        return new int[] {bytes, peak};
    }

    /**
     * 推流：PCM 送 Opus 编码器，按 AudioRules 的包格式写出。
     *
     * 采集读取在没有声音时可能一直阻塞，所以断开检测与每秒一次的停止检查放在旁路线程里，
     * 需要结束时直接关闭采集源让读取返回，再写结束包。
     */
    static void run(Source source, InputStream in, OutputStream out, Supplier<String> stop) {
        java.util.concurrent.atomic.AtomicReference<String> ended = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable release = () -> { if (released.compareAndSet(false, true)) source.close(); };
        Thread control = new Thread(() -> {
            try { while (in.read() != -1) { /* 客户端不发命令，只等断开。 */ } }
            catch (IOException ignored) { /* 连接关闭。 */ }
            ended.compareAndSet(null, AudioRules.END_CLOSED);
            release.run();
        }, "displayd-audio-control");
        control.setDaemon(true);
        control.start();
        Thread watchdog = new Thread(() -> {
            while (ended.get() == null) {
                String reason = stop.get();
                if (reason != null) { ended.compareAndSet(null, reason); release.run(); return; }
                try { Thread.sleep(1000); } catch (InterruptedException interrupted) { return; }
            }
        }, "displayd-audio-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        MediaCodec codec = null;
        try {
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, AudioRules.SAMPLE_RATE, AudioRules.CHANNELS);
            format.setInteger(MediaFormat.KEY_BIT_RATE, AudioRules.BIT_RATE);
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            byte[] pcm = new byte[3840];
            byte[] packet = new byte[AudioRules.MAX_PACKET_BYTES];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long frames = 0;
            while (ended.get() == null) {
                int read = source.read(pcm, pcm.length);
                if (read < 0) { ended.compareAndSet(null, AudioRules.END_CAPTURE_FAILED); break; }
                if (read == 0) idle();
                int offset = 0;
                while (offset < read) {
                    int index = codec.dequeueInputBuffer(10_000);
                    if (index < 0) break;
                    ByteBuffer input = codec.getInputBuffer(index);
                    int length = Math.min(input.remaining(), read - offset);
                    input.put(pcm, offset, length);
                    long ptsUs = frames * 1_000_000L / AudioRules.SAMPLE_RATE;
                    codec.queueInputBuffer(index, 0, length, ptsUs, 0);
                    frames += length / (2L * AudioRules.CHANNELS);
                    offset += length;
                }
                int index;
                while ((index = codec.dequeueOutputBuffer(info, 0)) >= 0) {
                    ByteBuffer output = codec.getOutputBuffer(index);
                    if (info.size > packet.length) throw new IOException("encoded packet exceeds budget");
                    output.position(info.offset); output.get(packet, 0, info.size);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    AudioRules.writePacket(out, config ? AudioRules.PACKET_CONFIG : AudioRules.PACKET_AUDIO,
                            packet, 0, info.size, info.presentationTimeUs);
                    codec.releaseOutputBuffer(index, false);
                }
                out.flush();
            }
        } catch (Exception error) {
            if (ended.compareAndSet(null, AudioRules.END_CAPTURE_FAILED))
                System.err.println("displayd audio stream stopped: " + error.getClass().getSimpleName());
        } finally {
            ended.compareAndSet(null, AudioRules.END_CLOSED);
            release.run();
            watchdog.interrupt();
            if (codec != null) {
                try { codec.stop(); } catch (RuntimeException ignored) { /* 编码器已出错。 */ }
                codec.release();
            }
            if (!AudioRules.END_CLOSED.equals(ended.get())) {
                try { AudioRules.writeEnd(out, ended.get()); } catch (IOException ignored) { /* 连接已断开。 */ }
            }
        }
    }

    /** 读取一块屏上运行的应用 uid：取该屏各根任务的组件包名，再按当前用户换算 uid。 */
    static Set<Integer> uidsOnDisplay(Context context, int displayId) throws Exception {
        Set<Integer> uids = new java.util.TreeSet<>();
        Object service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        java.util.List<?> tasks = (java.util.List<?>) service.getClass()
                .getMethod("getAllRootTaskInfosOnDisplay", int.class).invoke(service, displayId);
        int user = (Integer) Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
        Method uidOf = context.getPackageManager().getClass().getMethod("getPackageUidAsUser", String.class, int.class, int.class);
        for (Object task : tasks) {
            String[] names = (String[]) task.getClass().getField("childTaskNames").get(task);
            if (names == null) continue;
            for (String name : names) {
                int slash = name.indexOf('/');
                String pkg = slash > 0 ? name.substring(0, slash) : name;
                if (pkg.isEmpty() || pkg.equals("com.android.shell")) continue;
                try { uids.add((Integer) uidOf.invoke(context.getPackageManager(), pkg, 0, user)); }
                catch (ReflectiveOperationException missing) { /* 任务刚结束或包被卸载，跳过。 */ }
            }
        }
        return uids;
    }
}
