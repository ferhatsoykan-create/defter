package com.ferhat.defter;

import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer;
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions;
import com.google.mlkit.vision.digitalink.recognition.Ink;
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext;
import com.google.mlkit.vision.digitalink.recognition.WritingArea;

import org.json.JSONArray;
import org.json.JSONObject;

/** El yazısı tanıma. Türkçe model ilk kullanımda iner, sonra internetsiz çalışır. Ana iş parçacığında çağrılır. */
class InkReader {
    interface Reply {
        /** kind: "ok" (satır başına aday listesi), "dl" (model iniyor), "err" (kullanıcıya gösterilecek neden). */
        void send(String kind, String data);
    }

    private DigitalInkRecognitionModel model;
    private DigitalInkRecognizer reader;

    void read(String json, Reply reply) {
        try {
            JSONArray lines = new JSONArray(json);
            if (model == null) {
                DigitalInkRecognitionModelIdentifier id = DigitalInkRecognitionModelIdentifier.fromLanguageTag("tr-TR");
                if (id == null) { reply.send("err", "bu tablette Türkçe yazı tanıma yok"); return; }
                model = DigitalInkRecognitionModel.builder(id).build();
            }
            RemoteModelManager mm = RemoteModelManager.getInstance();
            mm.isModelDownloaded(model)
                .addOnSuccessListener(have -> {
                    if (have) { start(lines, reply); return; }
                    reply.send("dl", "");
                    mm.download(model, new DownloadConditions.Builder().build())
                        .addOnSuccessListener(v -> start(lines, reply))
                        .addOnFailureListener(e -> reply.send("err", "Türkçe yazı tanıma indirilemedi, internet bağlantısını kontrol et"));
                })
                .addOnFailureListener(e -> reply.send("err", "yazı tanıma açılamadı"));
        } catch (Exception e) {
            reply.send("err", "yazı tanıma açılamadı");
        }
    }

    private void start(JSONArray lines, Reply reply) {
        if (reader == null)
            reader = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model).setMaxResultCount(6).build());
        line(lines, 0, new JSONArray(), reply);
    }

    private void line(JSONArray lines, int n, JSONArray out, Reply reply) {
        if (n == lines.length()) { reply.send("ok", out.toString()); return; }
        try {
            JSONObject l = lines.getJSONObject(n);
            JSONArray strokes = l.getJSONArray("s");
            Ink.Builder ink = Ink.builder();
            for (int i = 0; i < strokes.length(); i++) {
                JSONArray p = strokes.getJSONArray(i);
                Ink.Stroke.Builder s = Ink.Stroke.builder();
                for (int k = 0; k + 2 < p.length(); k += 3)
                    s.addPoint(Ink.Point.create((float) p.getDouble(k), (float) p.getDouble(k + 1), p.getLong(k + 2)));
                ink.addStroke(s.build());
            }
            RecognitionContext ctx = RecognitionContext.builder()
                .setPreContext("")
                .setWritingArea(new WritingArea((float) l.getDouble("w"), (float) l.getDouble("h")))
                .build();
            reader.recognize(ink.build(), ctx)
                .addOnSuccessListener(r -> {
                    JSONArray c = new JSONArray();
                    for (int i = 0; i < r.getCandidates().size(); i++) c.put(r.getCandidates().get(i).getText());
                    out.put(c);
                    line(lines, n + 1, out, reply);
                })
                .addOnFailureListener(e -> skip(lines, n, out, reply));
        } catch (Exception e) {
            skip(lines, n, out, reply);
        }
    }

    /** Okunamayan satır boş kalır, öbür satırlar okunmaya devam eder. */
    private void skip(JSONArray lines, int n, JSONArray out, Reply reply) {
        out.put(new JSONArray());
        line(lines, n + 1, out, reply);
    }
}
