// Ponte entre o app e o runtime nativo (Capacitor). Este arquivo é
// escrito à mão (não é gerado pelo esbuild) e deve ser carregado DEPOIS
// de js/capacitor-bundle.js e ANTES de js/player.js no index.html.
//
// Dentro do app Android (Capacitor) usa o plugin nativo MediaSession,
// que mantém um foreground service rodando pra tocar áudio com a tela
// bloqueada ou o app em segundo plano. Na versão web (navegador comum,
// em happymusic-crn.pages.dev) cai pra Media Session Web API normal,
// que o Chrome já suporta nativamente.
(function (global) {
  'use strict';

  const isNative = !!(
    global.Capacitor &&
    typeof global.Capacitor.isNativePlatform === 'function' &&
    global.Capacitor.isNativePlatform()
  );

  // Dentro do app nativo, window.location.origin é um endereço local
  // interno do Capacitor (ex.: https://localhost), não o domínio real —
  // e é o domínio real que hospeda as Cloudflare Pages Functions
  // (/api/token, /api/refresh, /api/youtube-search) e que está
  // cadastrado no Google Cloud Console / assetlinks.json. Qualquer
  // chamada relativa a /api/... ou de redirect do OAuth precisa usar
  // isso em vez de window.location.origin quando isNative for true.
  global.NativeApiBase = isNative ? 'https://happymusic-crn.pages.dev' : '';

  const plugin = isNative && global.Capacitor.Plugins
    ? global.Capacitor.Plugins.MediaSession
    : null;

  const NativeMedia = {
    isNative: !!plugin,

    async setMetadata({ title, artist, album, artwork }) {
      if (plugin) {
        try { await plugin.setMetadata({ title, artist, album, artwork }); }
        catch (err) { console.warn('[NativeMedia] setMetadata falhou:', err); }
        return;
      }
      if ('mediaSession' in navigator) {
        navigator.mediaSession.metadata = new MediaMetadata({ title, artist, album, artwork });
      }
    },

    async setPlaybackState(state) {
      if (plugin) {
        try { await plugin.setPlaybackState({ playbackState: state }); }
        catch (err) { console.warn('[NativeMedia] setPlaybackState falhou:', err); }
        return;
      }
      if ('mediaSession' in navigator) {
        navigator.mediaSession.playbackState = state;
      }
    },

    setActionHandler(action, handler) {
      if (plugin) {
        // Método "callback" do plugin nativo (RETURN_CALLBACK): o Capacitor
        // devolve o id do callback (string), NÃO uma Promise — antes o
        // pacote npm do jofr embrulhava isso numa Promise pra gente;
        // agora que o plugin é próprio, chamar .catch() direto no retorno
        // dava "is not a function" e derrubava o play de toda faixa.
        try {
          const result = plugin.setActionHandler({ action }, handler ? (details) => handler(details) : null);
          if (result && typeof result.catch === 'function') {
            result.catch(err => console.warn('[NativeMedia] setActionHandler falhou:', err));
          }
        } catch (err) {
          console.warn('[NativeMedia] setActionHandler falhou:', err);
        }
        return;
      }
      if ('mediaSession' in navigator) {
        try { navigator.mediaSession.setActionHandler(action, handler); }
        catch { /* ação não suportada neste navegador, ignora */ }
      }
    },

    async setPositionState(state) {
      if (plugin) {
        try { await plugin.setPositionState(state); }
        catch (err) { console.warn('[NativeMedia] setPositionState falhou:', err); }
        return;
      }
      if ('mediaSession' in navigator && navigator.mediaSession.setPositionState) {
        try { navigator.mediaSession.setPositionState(state); }
        catch { /* posição inválida (ex.: duração ainda desconhecida), ignora */ }
      }
    },

    // ── Reprodução de verdade (ExoPlayer nativo, fora do WebView) ────
    // Ver NativePlayerService.java/NativePlayerPlugin.java. Só existe
    // dentro do app Android — na versão web (PWA no navegador) fica
    // undefined de propósito; quem chama confere isNative antes.
    //
    // items[0] é a faixa atual; o resto (opcional) é a fila seguinte já
    // preparada — é o que permite o ExoPlayer trocar de faixa sozinho
    // por várias músicas seguidas, mesmo com o app fechado (ver FASE 3
    // no NativePlayerService.java). Cada item: { id, title, artist,
    // album, artworkUrl } + OU { url, headers } (streaming do Drive) OU
    // { path } (arquivo já baixado). resumeSeconds retoma do ponto
    // exato (troca de faixa restaurada de uma sessão anterior).
    // repeatMode ('none'|'all'|'one') diz pro ExoPlayer dar a volta
    // sozinho quando a lista entregue acabar.
    // startIndex: posição, em items, da faixa que toca agora (as de antes dela
    // são o histórico, pro "anterior" funcionar direto no nativo).
    async load({ items, resumeSeconds, repeatMode, startIndex }) {
      if (!plugin) return;
      try { await plugin.load({ items, resumeSeconds, repeatMode, startIndex: startIndex || 0 }); }
      catch (err) { console.warn('[NativeMedia] load falhou:', err); }
    },

    async nativePlay() {
      if (!plugin) return;
      try { await plugin.nativePlay(); }
      catch (err) { console.warn('[NativeMedia] nativePlay falhou:', err); }
    },

    async nativePause() {
      if (!plugin) return;
      try { await plugin.nativePause(); }
      catch (err) { console.warn('[NativeMedia] nativePause falhou:', err); }
    },

    async nativeSeek(positionSeconds) {
      if (!plugin) return;
      try { await plugin.nativeSeek({ positionSeconds }); }
      catch (err) { console.warn('[NativeMedia] nativeSeek falhou:', err); }
    },

    // Normalização de volume entre músicas (só existe no app nativo).
    // get devolve true/false, ou null se não deu pra saber.
    // Credenciais do Drive pro serviço nativo renovar o token sozinho (assim
    // a música com o app fechado não para quando o token vence).
    // { refreshToken, apiBase, accessToken, expiresAt } ou { clear: true }.
    async setAuth(info) {
      if (!plugin) return;
      try { await plugin.setAuth(info || {}); }
      catch (err) { console.warn('[NativeMedia] setAuth falhou:', err); }
    },

    // Credenciais guardadas no nativo ({} se não há). Usado só pra recuperar o
    // login quando o localStorage do WebView foi perdido.
    async getAuth() {
      if (!plugin) return {};
      try { return (await plugin.getAuth()) || {}; }
      catch (err) { console.warn('[NativeMedia] getAuth falhou:', err); return {}; }
    },

    async getVolumeNormalization() {
      if (!plugin) return null;
      try {
        const r = await plugin.getVolumeNormalization();
        return !!(r && r.enabled);
      } catch (err) {
        console.warn('[NativeMedia] getVolumeNormalization falhou:', err);
        return null;
      }
    },

    // Repetir (none | all | one) valendo na hora no player nativo.
    async setRepeatMode(mode) {
      if (!plugin) return;
      try { await plugin.setRepeatMode({ repeatMode: mode }); }
      catch (err) { console.warn('[NativeMedia] setRepeatMode falhou:', err); }
    },

    // Troca histórico/próximas faixas SEM interromper a atual (aleatório, "A seguir",
    // repetir, reposição da fila). true se aplicou; false se o nativo não está
    // nessa faixa (ou é um app antigo sem o método) — aí o chamador recarrega.
    async replaceQueueAround({ currentId, history, upcoming, repeatMode }) {
      if (!plugin || typeof plugin.replaceQueueAround !== 'function') return false;
      try {
        const res = await plugin.replaceQueueAround({ currentId, history: history || [], upcoming: upcoming || [], repeatMode });
        return !!(res && res.ok);
      } catch (err) { console.warn('[NativeMedia] replaceQueueAround falhou:', err); return false; }
    },

    // Lista das músicas baixadas: o player nativo sorteia uma delas quando a fila
    // atual não tem nada que toque sem internet (funciona com o app fechado).
    async setOfflinePool(items) {
      if (!plugin) return;
      try { await plugin.setOfflinePool({ items: items || [] }); }
      catch (err) { console.warn('[NativeMedia] setOfflinePool falhou:', err); }
    },

    // Fala um aviso (respeita a chave "Avisos por voz").
    async speak(text) {
      if (!plugin || !text) return;
      try { await plugin.speak({ text }); }
      catch (err) { console.warn('[NativeMedia] speak falhou:', err); }
    },

    // Avisos por voz do serviço nativo (sem internet, música pulada...).
    // Pré-carregar as próximas músicas num cache temporário (plano B se a internet cair).
    // { enabled, mobile } — mobile = pode usar dados móveis. null se não deu pra saber.
    async getPrefetch() {
      if (!plugin) return null;
      try {
        const r = await plugin.getPrefetch();
        return { enabled: !!(r && r.enabled), mobile: !!(r && r.mobile) };
      } catch (err) {
        console.warn('[NativeMedia] getPrefetch falhou:', err);
        return null;
      }
    },

    async setPrefetch(enabled, mobile) {
      if (!plugin) return;
      try { await plugin.setPrefetch({ enabled: !!enabled, mobile: !!mobile }); }
      catch (err) { console.warn('[NativeMedia] setPrefetch falhou:', err); }
    },

    async getVoiceAlerts() {
      if (!plugin) return null;
      try {
        const r = await plugin.getVoiceAlerts();
        return !!(r && r.enabled);
      } catch (err) {
        console.warn('[NativeMedia] getVoiceAlerts falhou:', err);
        return null;
      }
    },

    async setVoiceAlerts(enabled) {
      if (!plugin) return;
      try { await plugin.setVoiceAlerts({ enabled: !!enabled }); }
      catch (err) { console.warn('[NativeMedia] setVoiceAlerts falhou:', err); }
    },

    async setVolumeNormalization(enabled) {
      if (!plugin) return;
      try { await plugin.setVolumeNormalization({ enabled: !!enabled }); }
      catch (err) { console.warn('[NativeMedia] setVolumeNormalization falhou:', err); }
    },

    // { playing, positionSeconds, durationSeconds, trackId }
    // opts.light: só tocando/posição/faixa (sem a fila) — pro relógio de 1 s.
    // Sem light, devolve também queue (ids na ordem do player) e index.
    async nativeGetState(opts) {
      if (!plugin) return null;
      try { return await plugin.nativeGetState({ light: !!(opts && opts.light) }); }
      catch (err) { console.warn('[NativeMedia] nativeGetState falhou:', err); return null; }
    },
  };

  // Estado do ExoPlayer mudou sozinho (tocou, pausou, terminou a
  // faixa, deu erro) — reencaminha como evento de window, no mesmo
  // estilo dos outros eventos nativos deste arquivo. player.js escuta
  // isso pra manter a UI em sincronia mesmo quando quem mudou o estado
  // foi um botão físico/notificação, não uma chamada da própria UI.
  if (plugin) {
    plugin.addListener('stateChanged', (data) => {
      global.dispatchEvent(new CustomEvent('hmNativeStateChanged', { detail: data }));
    });
    plugin.addListener('ended', () => {
      global.dispatchEvent(new CustomEvent('hmNativeEnded'));
    });
    // Aviso do serviço ("Sem internet. Vou tocar as músicas baixadas." etc.):
    // além de falado, aparece na tela quando o app está aberto.
    plugin.addListener('notice', (data) => {
      if (data && data.text && typeof UI !== 'undefined' && UI.showToast) UI.showToast(data.text, 4000);
    });
    plugin.addListener('error', (data) => {
      global.dispatchEvent(new CustomEvent('hmNativeError', { detail: data }));
    });
    // O ExoPlayer avançou/recuou sozinho pra uma faixa já preparada (ver
    // load() acima e FASE 3 no NativePlayerService.java) — inclusive
    // pode acontecer com o app fechado. player.js usa isso só pra manter
    // a própria marcação de "faixa atual" em dia.
    plugin.addListener('trackChanged', (data) => {
      global.dispatchEvent(new CustomEvent('hmNativeTrackChanged', { detail: data }));
    });
  }

  global.NativeMedia = NativeMedia;

  // ── Navegador externo (login do Google) ────────
  // O Google bloqueia login OAuth feito dentro de uma WebView embutida
  // (é assim que o app roda no Capacitor) — por política de segurança
  // deles, não dá pra contornar. A solução é abrir o login numa aba
  // do Chrome de verdade (Custom Tab) e, quando o Google redirecionar
  // de volta pro domínio do app, o Android entrega essa URL de volta
  // pro app através do App Links (ver AndroidManifest.xml).
  const browserPlugin = isNative && global.Capacitor.Plugins
    ? global.Capacitor.Plugins.Browser
    : null;
  const appPlugin = isNative && global.Capacitor.Plugins
    ? global.Capacitor.Plugins.App
    : null;

  const NativeBrowser = {
    isNative: !!browserPlugin,

    async open(url) {
      if (browserPlugin) {
        try { await browserPlugin.open({ url }); return; }
        catch (err) { console.warn('[NativeBrowser] open falhou:', err); }
      }
      window.location.href = url;
    },

    async close() {
      if (!browserPlugin) return;
      try { await browserPlugin.close(); }
      catch { /* já pode ter sido fechado pelo usuário, ignora */ }
    },
  };

  const NativeApp = {
    isNative: !!appPlugin,

    // handler(url: string) é chamado toda vez que o app é reaberto por
    // um link (ex.: voltando do login do Google).
    onUrlOpen(handler) {
      if (!appPlugin) return;
      appPlugin.addListener('appUrlOpen', (data) => {
        if (data && data.url) handler(data.url);
      });
    },
  };

  global.NativeBrowser = NativeBrowser;
  global.NativeApp = NativeApp;

  // ── Downloads em disco (armazenamento nativo) ──
  // Guarda os arquivos baixados no armazenamento privado do app
  // (Directory.Data), em vez do Cache Storage do WebView. Isso deixa o
  // HappyMusic no mesmo nível de proteção contra o Android apagar
  // arquivos sozinho por falta de espaço que apps nativos como o
  // Spotify usam — mas, assim como eles, continua sendo apagado se o
  // usuário mandar "Limpar dados" do app manualmente (isso é uma ação
  // do próprio Android que zera TODO o armazenamento privado do app,
  // não tem como nenhum app escapar disso).
  const fsPlugin = isNative && global.Capacitor.Plugins
    ? global.Capacitor.Plugins.Filesystem
    : null;

  const AUDIO_DIR = 'audio';
  const _audioPath = (id) => `${AUDIO_DIR}/${id}.bin`;

  // Garante que a pasta "audio" existe antes de baixar — só precisa
  // rodar de verdade uma vez (as chamadas seguintes caem no catch,
  // porque a pasta já existe, e isso é esperado/inofensivo).
  let _audioDirReady = false;
  async function _ensureAudioDir() {
    if (_audioDirReady) return;
    try { await fsPlugin.mkdir({ path: AUDIO_DIR, directory: 'DATA', recursive: true }); }
    catch { /* já existe — tudo certo */ }
    _audioDirReady = true;
  }

  // Quando um download falha, pergunta ao Drive o porquê (código + motivo).
  async function _probeDriveStatus(url, headers) {
    try {
      const r = await fetch(url, { headers: { ...(headers || {}), Range: 'bytes=0-0' } });
      if (r.ok) return null;
      let reason = '';
      try {
        const j = await r.json();
        reason = (j && j.error && ((j.error.errors && j.error.errors[0] && j.error.errors[0].reason) || j.error.message)) || '';
      } catch (_) { /* corpo sem JSON */ }
      return { status: r.status, reason };
    } catch (_) {
      return null;
    }
  }

  const NativeFS = {
    isNative: !!fsPlugin,

    // Baixa direto pro disco (sem passar pela RAM do WebView).
    // { url, headers } vem de Drive.getAudioDownloadInfo(fileId).
    async downloadAudio(id, { url, headers }) {
      // IMPORTANTE: ao contrário de writeFile/mkdir, o downloadFile do
      // Capacitor no Android IGNORA a opção "recursive" — não cria a
      // pasta de destino sozinho. Sem isso, todo primeiro download
      // falhava (pasta "audio" não existia ainda) de forma silenciosa.
      await _ensureAudioDir();
      let failure = null;
      try {
        await fsPlugin.downloadFile({
          url,
          headers,
          path: _audioPath(id),
          directory: 'DATA',
          recursive: true,
        });
      } catch (err) {
        failure = err;
      }
      // O downloadFile não confere o código HTTP: se o Drive responde 401/403, a
      // mensagem de erro (poucos bytes) pode ser gravada como se fosse a música —
      // aí ela aparece como "baixada" e nunca toca. Arquivo minúsculo = erro.
      if (!failure) {
        try {
          const st = await fsPlugin.stat({ path: _audioPath(id), directory: 'DATA' });
          if (typeof st.size === 'number' && st.size < 8192) {
            failure = new Error('arquivo baixado pequeno demais (' + st.size + ' bytes)');
          }
        } catch (err) {
          failure = err;
        }
      }
      if (failure) {
        try { await fsPlugin.deleteFile({ path: _audioPath(id), directory: 'DATA' }); } catch (_) { /* nada gravado */ }
        const probe = await _probeDriveStatus(url, headers);
        throw new Error(probe
          ? 'Drive HTTP ' + probe.status + (probe.reason ? ' (' + probe.reason + ')' : '')
          : ((failure && failure.message) || 'falha no download'));
      }
    },

    // URL que o <audio> consegue tocar direto do arquivo no disco.
    // Importante: getUri() do plugin NÃO confere se o arquivo existe de
    // verdade (só monta o caminho teórico) — por isso confirma primeiro
    // com stat(), que falha de verdade quando o arquivo não existe.
    async getAudioSrc(id) {
      try {
        await fsPlugin.stat({ path: _audioPath(id), directory: 'DATA' });
        const { uri } = await fsPlugin.getUri({ path: _audioPath(id), directory: 'DATA' });
        return global.Capacitor.convertFileSrc(uri);
      } catch {
        return null; // não baixada
      }
    },

    // Caminho "cru" do arquivo (file:///...), sem o convertFileSrc()
    // acima — aquela conversão só serve pro WebView; o ExoPlayer nativo
    // (ver NativePlayerService.java) precisa do caminho de verdade.
    async getAudioPath(id) {
      try {
        await fsPlugin.stat({ path: _audioPath(id), directory: 'DATA' });
        const { uri } = await fsPlugin.getUri({ path: _audioPath(id), directory: 'DATA' });
        return uri;
      } catch {
        return null; // não baixada
      }
    },

    async hasAudio(id) {
      try { await fsPlugin.stat({ path: _audioPath(id), directory: 'DATA' }); return true; }
      catch { return false; }
    },

    async deleteAudio(id) {
      try { await fsPlugin.deleteFile({ path: _audioPath(id), directory: 'DATA' }); }
      catch { /* já não existia, ignora */ }
    },

    // Lista os ids já baixados (lido do disco — fonte de verdade real).
    async listDownloadedIds() {
      try {
        const { files } = await fsPlugin.readdir({ path: AUDIO_DIR, directory: 'DATA' });
        return files
          .filter(f => f.type === 'file' && f.name.endsWith('.bin'))
          .map(f => f.name.replace(/\.bin$/, ''));
      } catch {
        return []; // pasta ainda não existe (nenhum download feito)
      }
    },

    async clearAll() {
      try { await fsPlugin.rmdir({ path: AUDIO_DIR, directory: 'DATA', recursive: true }); }
      catch { /* pasta já não existia, ignora */ }
    },

    // Soma o tamanho de tudo que já foi baixado (bytes).
    async totalBytes() {
      try {
        const { files } = await fsPlugin.readdir({ path: AUDIO_DIR, directory: 'DATA' });
        let total = 0;
        for (const f of files) total += f.size || 0;
        return total;
      } catch {
        return 0;
      }
    },
  };

  global.NativeFS = NativeFS;
})(window);
