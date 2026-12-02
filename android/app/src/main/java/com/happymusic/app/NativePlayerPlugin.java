package com.happymusic.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.IBinder;
import android.support.v4.media.session.PlaybackStateCompat;
import android.util.Base64;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

// Ponte JS <-> NativePlayerService. Mantém o mesmo nome de plugin
// ("MediaSession") e os mesmos métodos de metadata/ações que o
// @jofr/capacitor-media-session já tinha (setMetadata, setPlaybackState,
// setPositionState, setActionHandler) — native-bridge.js não precisa
// mudar nada disso. Os métodos novos (load/nativePlay/nativePause/
// nativeSeek/nativeGetState) são o que dá acesso ao ExoPlayer de
// verdade dentro do NativePlayerService.
@CapacitorPlugin(name = "MediaSession")
public class NativePlayerPlugin extends Plugin {
    private static final String TAG = "NativePlayerPlugin";

    private String title = "";
    private String artist = "";
    private String album = "";
    private Bitmap artwork = null;
    private final Map<String, PluginCall> actionHandlers = new HashMap<>();

    private NativePlayerService service = null;
    private final List<Runnable> pendingWhenReady = new ArrayList<>();

    // Reabrir o app (nova Activity/WebView) cria uma NOVA instância deste
    // plugin, com `service` null — mas o NativePlayerService pode estar
    // vivo, tocando em segundo plano (ele sobrevive ao app fechado). Antes
    // nada religava os dois até o JS chamar algum método que fizesse o
    // bind; nesse meio tempo nativeGetState() respondia "nada tocando" e
    // o app mostrava a faixa antiga, não a que estava tocando de verdade.
    // Aqui religamos já no carregamento do plugin (thread principal), o
    // que também devolve ao serviço a referência do plugin novo (é por
    // ela que chegam os eventos de faixa/estado) e o intent da notificação.
    @Override
    public void load() {
        super.load();
        adoptRunningService();
    }

    private void adoptRunningService() {
        if (service != null) return;
        NativePlayerService running = NativePlayerService.getRunningInstance();
        if (running == null) return;
        service = running;
        Intent intent = getActivity() != null ? new Intent(getActivity(), getActivity().getClass()) : null;
        service.connectAndInitialize(this, intent);
    }

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
            NativePlayerService.LocalBinder binder = (NativePlayerService.LocalBinder) iBinder;
            service = binder.getService();
            Intent intent = new Intent(getActivity(), getActivity().getClass());
            service.connectAndInitialize(NativePlayerPlugin.this, intent);
            pushMetadataToService();

            for (Runnable r : pendingWhenReady) r.run();
            pendingWhenReady.clear();
        }

        @Override
        public void onServiceDisconnected(ComponentName componentName) {
            Log.d(TAG, "Desconectado do NativePlayerService");
            service = null;
        }
    };

    // Garante que o serviço existe e está conectado antes de rodar
    // "action". Se ainda não conectou (primeira vez), guarda a ação e
    // roda assim que o onServiceConnected disparar.
    private void ensureServiceThen(Runnable action) {
        Intent intent = new Intent(getContext(), NativePlayerService.class);
        // Sobe (ou re-sobe) o serviço em foreground quando preciso: ele pode ter
        // se desligado sozinho por ociosidade (pausado há muito tempo — o estado
        // fica salvo em PlaybackStore). Se já está em foreground, nem mexe.
        if (service == null || !service.isForegroundActive()) {
            try {
                ContextCompat.startForegroundService(getContext(), intent);
            } catch (Exception e) {
                Log.w(TAG, "Não foi possível iniciar o serviço de áudio", e);
            }
        }
        if (service != null) {
            action.run();
            return;
        }
        pendingWhenReady.add(action);
        getContext().bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);
    }

    private void pushMetadataToService() {
        if (service == null) return;
        service.setTitle(title);
        service.setArtist(artist);
        service.setAlbum(album);
        service.setArtwork(artwork);
        service.update();
    }

    private Bitmap urlToBitmap(String url) throws Exception {
        if (url.startsWith("http")) {
            HttpURLConnection connection = (HttpURLConnection) (new URL(url)).openConnection();
            connection.setDoInput(true);
            connection.connect();
            InputStream inputStream = connection.getInputStream();
            return BitmapFactory.decodeStream(inputStream);
        }
        int base64Index = url.indexOf(";base64,");
        if (base64Index != -1) {
            String base64Data = url.substring(base64Index + 8);
            byte[] decoded = Base64.decode(base64Data, Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(decoded, 0, decoded.length);
        }
        return null;
    }

    // ── Metadata / MediaSession (mesma API do plugin antigo) ────────

    @PluginMethod
    public void setMetadata(PluginCall call) {
        title = call.getString("title", title);
        artist = call.getString("artist", artist);
        album = call.getString("album", album);

        JSArray artworkArray = call.getArray("artwork");
        if (artworkArray != null) {
            try {
                List<JSONObject> artworkList = artworkArray.toList();
                for (JSONObject art : artworkList) {
                    String src = art.optString("src", null);
                    if (src != null) {
                        try { this.artwork = urlToBitmap(src); }
                        catch (Exception e) { Log.w(TAG, "Falha ao carregar a capa da faixa", e); }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Falha ao ler artwork", e);
            }
        }

        if (service != null) pushMetadataToService();
        call.resolve();
    }

    // Estado (tocando/pausado) e posição agora vêm SÓ do ExoPlayer, dentro do
    // serviço — é ele quem sabe a verdade. Antes o JS também empurrava isso
    // por cima, e um aviso atrasado do JS podia desfazer o certo (notificação
    // mostrando "pausar" com a música parada, barra de progresso voltando).
    // Os métodos continuam existindo só pra versões antigas do JS não quebrarem.
    @PluginMethod
    public void setPlaybackState(PluginCall call) {
        call.resolve();
    }

    @PluginMethod
    public void setPositionState(PluginCall call) {
        call.resolve();
    }

    @PluginMethod(returnType = PluginMethod.RETURN_CALLBACK)
    public void setActionHandler(PluginCall call) {
        call.setKeepAlive(true);
        actionHandlers.put(call.getString("action"), call);
        if (service != null) service.updatePossibleActions();
    }

    public boolean hasActionHandler(String action) {
        PluginCall call = actionHandlers.get(action);
        return call != null && !call.getCallbackId().equals(PluginCall.CALLBACK_ID_DANGLING);
    }

    public void actionCallback(String action) {
        actionCallback(action, new JSObject());
    }

    public void actionCallback(String action, JSObject data) {
        PluginCall call = actionHandlers.get(action);
        if (call != null && !call.getCallbackId().equals(PluginCall.CALLBACK_ID_DANGLING)) {
            data.put("action", action);
            call.resolve(data);
        } else {
            Log.d(TAG, "Sem handler pra ação " + action);
        }
    }

    // ── Reprodução de verdade (ExoPlayer dentro do NativePlayerService) ──

    // items[0] é a faixa atual, items[1] (se vier) é a próxima já
    // preparada — ver NativePlayerService.QueueItem/loadQueueAndPlay.
    // Assim, se a atual terminar com o app fechado, o ExoPlayer já tem
    // pra onde ir sozinho, sem precisar do JS (ver FASE 3 no topo do
    // NativePlayerService.java).
    @PluginMethod
    public void load(PluginCall call) {
        final double resumeSeconds = call.getDouble("resumeSeconds", 0.0);
        final long resumeMs = Math.round(resumeSeconds * 1000);

        final List<NativePlayerService.QueueItem> queueItems = parseQueueItems(call.getArray("items"));

        final String repeatMode = call.getString("repeatMode", "none");
        final int startIndex = call.getInt("startIndex", 0);

        ensureServiceThen(() -> service.loadQueueAndPlay(queueItems, startIndex, resumeMs, repeatMode));
        call.resolve();
    }

    // JSArray de faixas -> lista de QueueItem (mesmo formato de load()).
    private static List<NativePlayerService.QueueItem> parseQueueItems(JSArray itemsArray) {
        final List<NativePlayerService.QueueItem> queueItems = new ArrayList<>();
        if (itemsArray != null) {
            try {
                for (JSONObject obj : itemsArray.<JSONObject>toList()) {
                    NativePlayerService.QueueItem item = new NativePlayerService.QueueItem();
                    item.id = obj.optString("id", null);
                    item.title = obj.optString("title", "");
                    item.artist = obj.optString("artist", "");
                    item.album = obj.optString("album", "");
                    item.artworkUrl = obj.optString("artworkUrl", null);
                    item.url = obj.optString("url", null);
                    item.path = obj.optString("path", null);
                    JSONObject headersObj = obj.optJSONObject("headers");
                    if (headersObj != null) {
                        Map<String, String> headers = new HashMap<>();
                        Iterator<String> keys = headersObj.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            headers.put(k, headersObj.optString(k, ""));
                        }
                        item.headers = headers;
                    }
                    queueItems.add(item);
                }
            } catch (Exception e) {
                Log.w(TAG, "Falha ao ler a fila enviada pro player nativo", e);
            }
        }
        return queueItems;
    }

    // Troca histórico e próximas faixas sem interromper a atual. Resolve { ok }.
    @PluginMethod
    public void replaceQueueAround(PluginCall call) {
        final List<NativePlayerService.QueueItem> history = parseQueueItems(call.getArray("history"));
        final List<NativePlayerService.QueueItem> upcoming = parseQueueItems(call.getArray("upcoming"));
        final String currentId = call.getString("currentId");
        final String repeatMode = call.getString("repeatMode", "none");
        if (service == null) {
            JSObject r = new JSObject();
            r.put("ok", false);
            call.resolve(r);
            return;
        }
        service.replaceQueueAround(history, upcoming, currentId, repeatMode, ok -> {
            JSObject r = new JSObject();
            r.put("ok", ok);
            call.resolve(r);
        });
    }

    // Normalização de volume: a configuração fica gravada no aparelho (não
    // precisa do serviço rodando); se o serviço já existe, é avisado na hora.
    @PluginMethod
    public void setVolumeNormalization(PluginCall call) {
        boolean enabled = call.getBoolean("enabled", true);
        VolumeNormalizer.saveEnabled(getContext(), enabled);
        if (service != null) service.onNormalizationSettingChanged();
        call.resolve();
    }

    // Credenciais do Drive pro serviço renovar o token sozinho (ver DriveAuth).
    // clear=true no logout: esquece as credenciais e a fila salva.
    @PluginMethod
    public void setAuth(PluginCall call) {
        if (Boolean.TRUE.equals(call.getBoolean("clear", false))) {
            DriveAuth.clear(getContext());
            PlaybackStore.clear(getContext());
            TrackCache.clear(getContext());
        } else {
            Double expiresAt = call.getDouble("expiresAt");
            DriveAuth.save(getContext(),
                    call.getString("refreshToken"),
                    call.getString("apiBase"),
                    call.getString("accessToken"),
                    expiresAt == null ? 0L : expiresAt.longValue());
        }
        call.resolve();
    }

    // Devolve as credenciais guardadas no nativo (ou vazio). O JS usa isso pra
    // recuperar a sessão se o localStorage do WebView tiver sido perdido.
    @PluginMethod
    public void getAuth(PluginCall call) {
        com.getcapacitor.JSObject out = new com.getcapacitor.JSObject();
        org.json.JSONObject snap = DriveAuth.snapshot(getContext());
        if (snap != null) {
            try {
                out.put("refreshToken", snap.getString("refreshToken"));
                out.put("accessToken", snap.optString("accessToken", ""));
                out.put("expiresAt", snap.optDouble("expiresAt", 0));
            } catch (Exception ignored) { }
        }
        call.resolve(out);
    }

    // Fala um aviso do app (ex.: "sessão venceu, entre de novo"), respeitando a
    // chave "Avisos por voz". Funciona mesmo sem música tocando.
    @PluginMethod
    public void speak(PluginCall call) {
        final String text = call.getString("text");
        if (text == null || text.isEmpty() || !NativePlayerService.readVoiceAlerts(getContext())) {
            call.resolve();
            return;
        }
        NativePlayerService running = NativePlayerService.getRunningInstance();
        if (running != null) {
            running.speakNotice(text);
        } else {
            // Serviço parado (nada tocando): usa a gravação se existir; senão a voz do Android.
            final java.util.List<Integer> clips = VoiceClips.resolve(getContext(), text);
            if (clips != null && getActivity() != null) {
                getActivity().runOnUiThread(() -> VoiceClips.play(getContext(), clips, null));
            } else {
                speakStandalone(text);
            }
        }
        call.resolve();
    }

    private android.speech.tts.TextToSpeech standaloneTts;

    private void speakStandalone(final String text) {
        if (getActivity() == null) return;
        getActivity().runOnUiThread(() -> {
            try {
                if (standaloneTts != null) {
                    standaloneTts.stop();
                    standaloneTts.shutdown();
                }
                final android.speech.tts.TextToSpeech[] holder = new android.speech.tts.TextToSpeech[1];
                holder[0] = new android.speech.tts.TextToSpeech(getContext().getApplicationContext(), status -> {
                    if (status != android.speech.tts.TextToSpeech.SUCCESS || holder[0] == null) return;
                    holder[0].setLanguage(new java.util.Locale("pt", "BR"));
                    holder[0].speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "hm-login");
                });
                standaloneTts = holder[0];
            } catch (Exception ignored) { }
        });
    }

    // Muda o modo de repetição ('none'|'all'|'one') do player nativo na hora.
    @PluginMethod
    public void setRepeatMode(PluginCall call) {
        if (service != null) service.nativeSetRepeatMode(call.getString("repeatMode", "none"));
        call.resolve();
    }

    // Lista das músicas baixadas (pra o player achar uma que toque sem internet,
    // mesmo com o app fechado).
    @PluginMethod
    public void setOfflinePool(PluginCall call) {
        JSArray items = call.getArray("items");
        OfflinePool.save(getContext(), items != null ? items.toString() : "[]");
        call.resolve();
    }

    // Avisos por voz (sem internet, música pulada...): ligado/desligado nas configurações.
    @PluginMethod
    public void setVoiceAlerts(PluginCall call) {
        NativePlayerService.saveVoiceAlerts(getContext(), call.getBoolean("enabled", true));
        call.resolve();
    }

    // Pré-carregar as próximas músicas da fila num cache temporário (plano B se a
    // internet cair). mobile = pode usar dados móveis (padrão: sim).
    @PluginMethod
    public void setPrefetch(PluginCall call) {
        TrackCache.saveSettings(getContext(),
                call.getBoolean("enabled", true), call.getBoolean("mobile", true));
        if (service != null) service.onPrefetchSettingsChanged();
        call.resolve();
    }

    @PluginMethod
    public void getPrefetch(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("enabled", TrackCache.prefetchEnabled(getContext()));
        ret.put("mobile", TrackCache.prefetchOnMobile(getContext()));
        call.resolve(ret);
    }

    @PluginMethod
    public void getVoiceAlerts(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("enabled", NativePlayerService.readVoiceAlerts(getContext()));
        call.resolve(ret);
    }

    @PluginMethod
    public void getVolumeNormalization(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("enabled", VolumeNormalizer.readEnabled(getContext()));
        call.resolve(ret);
    }

    @PluginMethod
    public void nativePlay(PluginCall call) {
        ensureServiceThen(() -> service.nativePlay());
        call.resolve();
    }

    @PluginMethod
    public void nativePause(PluginCall call) {
        if (service != null) service.nativePause();
        call.resolve();
    }

    @PluginMethod
    public void nativeSeek(PluginCall call) {
        double seconds = call.getDouble("positionSeconds", 0.0);
        if (service != null) service.nativeSeekTo(Math.round(seconds * 1000));
        call.resolve();
    }

    @PluginMethod
    public void nativeGetState(PluginCall call) {
        // light=true: só tocando/posição/faixa (o JS consulta isso a cada segundo
        // pra mover a barra de progresso — não precisa da fila toda).
        final boolean light = Boolean.TRUE.equals(call.getBoolean("light", false));
        JSObject ret = new JSObject();
        List<String> queueIds = new ArrayList<>();
        int queueIndex = 0;
        if (service != null && service.getCurrentMediaId() != null) {
            ret.put("playing", service.isPlayingNow());
            ret.put("positionSeconds", service.getPositionMs() / 1000.0);
            ret.put("durationSeconds", service.getDurationMs() / 1000.0);
            ret.put("trackId", service.getCurrentMediaId());
            if (!light) {
                queueIds = service.getQueueIds();
                queueIndex = service.getCurrentIndex();
            }
        } else {
            // Serviço ainda não está rodando (app recém-aberto depois de fechado
            // ou de o sistema matar tudo): responde com o que ficou salvo no
            // aparelho — assim a tela mostra a música e a posição certas.
            PlaybackStore.Snapshot snap = PlaybackStore.read(getContext());
            if (snap != null) {
                ret.put("playing", false);
                ret.put("positionSeconds", snap.positionMs / 1000.0);
                ret.put("durationSeconds", 0);
                ret.put("trackId", snap.currentId());
                if (!light) {
                    for (NativePlayerService.QueueItem it : snap.items) queueIds.add(it.id == null ? "" : it.id);
                    queueIndex = snap.index;
                }
            } else {
                ret.put("playing", false);
                ret.put("positionSeconds", 0);
                ret.put("durationSeconds", 0);
                ret.put("trackId", null);
            }
        }
        ret.put("queue", new org.json.JSONArray(queueIds));
        ret.put("index", queueIndex);
        call.resolve(ret);
    }

    // Chamado pelo NativePlayerService quando o ExoPlayer muda de
    // estado sozinho (ver player.js: escuta "hmNativeStateChanged" /
    // "hmNativeEnded" / "hmNativeError" através do native-bridge.js).
    public void notifyStateChanged(boolean playing, long positionMs, long durationMs) {
        JSObject data = new JSObject();
        data.put("playing", playing);
        data.put("positionSeconds", positionMs / 1000.0);
        data.put("durationSeconds", durationMs / 1000.0);
        notifyListeners("stateChanged", data);
    }

    public void notifyEnded() {
        notifyListeners("ended", new JSObject());
    }

    // Aviso falado pelo serviço (ex.: "Sem internet...") — o JS mostra também na tela.
    public void notifyNotice(String text) {
        JSObject data = new JSObject();
        data.put("text", text);
        notifyListeners("notice", data);
    }

    public void notifyError(String message) {
        JSObject data = new JSObject();
        data.put("message", message != null ? message : "Erro de reprodução");
        notifyListeners("error", data);
    }

    // O ExoPlayer trocou de faixa sozinho (ver
    // NativePlayerService.onMediaItemTransition) — o JS usa isso só pra
    // manter sua própria marcação de "faixa atual" em dia, sem recarregar
    // nada (a faixa já está tocando de verdade).
    public void notifyTrackChanged(String trackId) {
        JSObject data = new JSObject();
        data.put("trackId", trackId);
        notifyListeners("trackChanged", data);
    }
}
