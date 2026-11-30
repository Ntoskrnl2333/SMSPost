package cn.ntoskrnl2333.smspost;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 短信投递器：从待发送队列取数据、同步 POST、回写结果。
 *
 * 2.2.1 修复：
 *  - 一次 flush 会把队列排空（原来只处理一批 20 条，积压会一直堆着）；
 *  - 网络类失败（DNS / 连接 / 超时 / 5xx）不再计入 attempts。原来 5 次失败就
 *    把短信永久丢弃，断网几天等于把这几天的短信全丢了；
 *  - 网络失败后做 30s→16min 的退避，避免每次心跳都白白等 20s 超时；
 *  - 队列状态变化后广播 ACTION_LOGS_CHANGED，界面不用手动刷新。
 */
public final class SmsFlusher {

    private static final String TAG = "SmsPostFlusher";
    private static final int BATCH_SIZE = 20;
    /** 单次补发最多处理多少条，避免大量积压时长时间占着线程不放。 */
    private static final int MAX_PER_RUN = 200;

    private static final String PREF = "smspost_flush";
    private static final String KEY_RETRY_AFTER = "retry_after";
    private static final String KEY_FAIL_COUNT = "fail_count";

    /** 队列或投递状态变化后，通知界面刷新列表。 */
    public static final String ACTION_LOGS_CHANGED = "cn.ntoskrnl2333.smspost.LOGS_CHANGED";

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build();

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    /** 单飞锁：服务、Job、小部件可能同时触发补发，避免同一批短信被重复发送。 */
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private SmsFlusher() {
    }

    public static void flushAsync(Context context) {
        final Context app = context.getApplicationContext();
        if (!RUNNING.compareAndSet(false, true)) {
            Log.d(TAG, "flush already running, skip async");
            return;
        }
        new Thread(() -> {
            try {
                flushInternal(app);
            } catch (Throwable t) {
                Log.w(TAG, "flush failed", t);
            } finally {
                RUNNING.set(false);
            }
        }, "smspost-flush").start();
    }

    public static int flushBlocking(Context context) {
        if (!RUNNING.compareAndSet(false, true)) {
            Log.d(TAG, "flush already running, skip blocking");
            return 0;
        }
        try {
            return flushInternal(context);
        } finally {
            RUNNING.set(false);
        }
    }

    /** 通知界面：队列或日志有变化。 */
    public static void notifyLogsChanged(Context context) {
        Intent intent = new Intent(ACTION_LOGS_CHANGED).setPackage(context.getPackageName());
        try {
            context.sendBroadcast(intent);
        } catch (Exception e) {
            Log.w(TAG, "notify logs changed failed", e);
        }
    }

    private static int flushInternal(Context context) {
        ConfigManager config = new ConfigManager(context);
        String url = config.getUrl();
        if (url == null || url.trim().isEmpty()) {
            Log.d(TAG, "url not configured, skip flush");
            return 0;
        }
        if (System.currentTimeMillis() < prefs(context).getLong(KEY_RETRY_AFTER, 0L)) {
            Log.d(TAG, "flush backed off, skip");
            return 0;
        }

        int handled = 0;
        boolean networkFailure = false;
        LogDatabaseHelper db = new LogDatabaseHelper(context);
        try {
            while (handled < MAX_PER_RUN) {
                List<LogDatabaseHelper.PendingSms> pending = db.getPending(BATCH_SIZE);
                if (pending.isEmpty()) {
                    break;
                }
                Log.i(TAG, "flushing " + pending.size() + " pending sms");
                boolean stop = false;
                for (LogDatabaseHelper.PendingSms sms : pending) {
                    Delivery delivery = postOne(context, config, url, sms);
                    db.markResult(sms.id, delivery.ok, delivery.retryable, delivery.status);
                    handled++;
                    if (!delivery.ok && delivery.retryable) {
                        // 断网 / 超时 / 服务端 5xx：本轮到此为止，剩下的下次再发。
                        networkFailure = true;
                        stop = true;
                        break;
                    }
                }
                if (stop) {
                    break;
                }
            }
        } catch (Throwable t) {
            networkFailure = true;
            Log.w(TAG, "flush failed", t);
        } finally {
            db.close();
        }

        if (networkFailure) {
            backoff(context);
            KeepAliveManager.requestFlushJob(context);
        } else {
            resetBackoff(context);
        }
        if (handled > 0) {
            notifyLogsChanged(context);
            StatusWidgetProvider.refreshAll(context);
        }
        return handled;
    }

    private static Delivery postOne(Context context, ConfigManager config, String url,
                                    LogDatabaseHelper.PendingSms sms) {
        JSONObject json = new JSONObject();
        try {
            json.put("sender", sms.sender);
            json.put("content", sms.content);
            json.put("timestamp", sms.timestamp);
        } catch (JSONException e) {
            return new Delivery(false, false,
                    context.getString(R.string.status_failed, String.valueOf(e.getMessage())));
        }

        RequestBody body = RequestBody.create(json.toString(), JSON);
        Request.Builder builder = new Request.Builder().url(url).post(body);
        String user = config.getUser();
        String pass = config.getPass();
        if (user != null && !user.isEmpty()) {
            builder.header("Authorization", Credentials.basic(user, pass));
        }

        try (Response response = CLIENT.newCall(builder.build()).execute()) {
            if (response.isSuccessful()) {
                return new Delivery(true, false, context.getString(R.string.status_success));
            }
            int code = response.code();
            boolean retryable = code >= 500 || code == 408 || code == 429;
            return new Delivery(false, retryable,
                    context.getString(R.string.status_failed_code, code));
        } catch (IOException e) {
            Log.e(TAG, "post failed for sms " + sms.id, e);
            return new Delivery(false, true,
                    context.getString(R.string.status_failed, String.valueOf(e.getMessage())));
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 网络失败后指数退避：30 s、1 min、2 min……最多 16 min。 */
    private static void backoff(Context context) {
        SharedPreferences prefs = prefs(context);
        int fails = Math.min(prefs.getInt(KEY_FAIL_COUNT, 0) + 1, 6);
        long delayMs = TimeUnit.SECONDS.toMillis(30L << (fails - 1));
        prefs.edit()
                .putInt(KEY_FAIL_COUNT, fails)
                .putLong(KEY_RETRY_AFTER, System.currentTimeMillis() + delayMs)
                .apply();
    }

    private static void resetBackoff(Context context) {
        SharedPreferences prefs = prefs(context);
        if (prefs.getInt(KEY_FAIL_COUNT, 0) == 0 && prefs.getLong(KEY_RETRY_AFTER, 0L) == 0L) {
            return;
        }
        prefs.edit().putInt(KEY_FAIL_COUNT, 0).putLong(KEY_RETRY_AFTER, 0L).apply();
    }

    private static final class Delivery {
        final boolean ok;
        /** 网络类失败还能重试；服务端明确拒绝（4xx）就不必再试。 */
        final boolean retryable;
        final String status;

        Delivery(boolean ok, boolean retryable, String status) {
            this.ok = ok;
            this.retryable = retryable;
            this.status = status;
        }
    }
}
