-keep class dz.mesrs.webetu.webetu_reservation.worker.ReservationWorker { *; }
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keepattributes *Annotation*
