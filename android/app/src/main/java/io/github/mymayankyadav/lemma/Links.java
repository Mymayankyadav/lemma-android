package io.github.mymayankyadav.lemma;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

/**
 * N123 · N0 every way into the app from a system surface opens an App Link to a route (`/review`, `/focus?finish=1`),
 * delivered to MainActivity, where Capacitor's App plugin hands it to the web layer's router. One path, one parser.
 */
public final class Links {
    private Links() {}

    public static final String ORIGIN = "https://mymayankyadav.github.io/lemma/";

    /** The App Link for an in-app route. Routes must start with "/" (anything else opens Today). Pure. */
    public static String url(String route) {
        String safe = route != null && route.startsWith("/") && route.length() < 2048 ? route : "/";
        return ORIGIN + "#" + safe;
    }

    /** Accept only the bounded UPI pay shape constructed by Money's guarded handoff. */
    public static boolean validUpi(String value) {
        if(value==null || value.length()>2048) return false;
        try {
            java.net.URI uri=new java.net.URI(value);
            if(!"upi".equals(uri.getScheme()) || !"pay".equals(uri.getRawAuthority()) || uri.getRawFragment()!=null
                || (uri.getRawPath()!=null && !uri.getRawPath().isEmpty()) || uri.getRawQuery()==null) return false;
            java.util.Set<String> allowed=new java.util.HashSet<>(java.util.Arrays.asList("pa","pn","am","cu","tn","tr"));
            java.util.Map<String,String> fields=new java.util.HashMap<>();
            for(String part:uri.getRawQuery().split("&",-1)) {
                int separator=part.indexOf('=');
                if(separator<1) return false;
                String name=java.net.URLDecoder.decode(part.substring(0,separator),"UTF-8");
                String text=java.net.URLDecoder.decode(part.substring(separator+1),"UTF-8");
                if(!allowed.contains(name) || fields.containsKey(name) || text.matches("(?s).*[\\p{Cc}\\p{Cf}].*")) return false;
                fields.put(name,text);
            }
            String payee=fields.get("pa"),amount=fields.get("am"),name=fields.get("pn"),reference=fields.get("tr"),note=fields.get("tn");
            if(payee==null || !payee.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}@[a-zA-Z][a-zA-Z0-9.-]{1,63}") || !"INR".equals(fields.get("cu"))) return false;
            if(name==null || name.trim().isEmpty() || name.length()>120 || reference==null || !reference.matches("[A-Za-z0-9_-]{1,128}")
                || (note!=null && note.length()>80)) return false;
            if(amount==null || !amount.matches("[0-9]{1,9}(?:\\.[0-9]{1,2})?")) return false;
            java.math.BigDecimal number=new java.math.BigDecimal(amount);
            return number.signum()>0 && number.compareTo(new java.math.BigDecimal("10000"))<=0;
        } catch(Exception invalid) { return false; }
    }

    public static Intent intent(Context context, String route) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(url(route)))
            .setClass(context, LemmaEntrance.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    public static PendingIntent pending(Context context, String route, int requestCode) {
        return PendingIntent.getActivity(context, requestCode, intent(context, route),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
