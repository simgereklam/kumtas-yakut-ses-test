package tr.com.kumtas.yakut.aectest.audio;
import android.content.Context;
import java.io.*;
import java.util.*;
import org.json.JSONObject;
final class OfflineAnswerIndex {
 private final JSONObject records;
 OfflineAnswerIndex(Context c) throws Exception {
  try(InputStream in=c.getAssets().open("yakut-sesler/manifest.json"); ByteArrayOutputStream out=new ByteArrayOutputStream()){
   byte[] b=new byte[8192]; int n; while((n=in.read(b))>0)out.write(b,0,n);
   records=new JSONObject(out.toString("UTF-8"));
  }
 }
 private static Set<String> tokens(String s){
  Set<String> result=new HashSet<>();
  for(String w:s.toLowerCase(new Locale("tr","TR")).replaceAll("[^\\p{L}0-9 ]"," ").split(" +")){
   if(w.length()<4||Arrays.asList("yakut","nedir","nasıl","bilgi","verir","misin","hakkında","anlat","devam").contains(w))continue;
   result.add(w.length()>5?w.substring(0,5):w);
  }
  return result;
 }
 String find(String question){
  Set<String> q=tokens(question); if(q.isEmpty())return null;
  String best=null; double score=0;
  Iterator<String> it=records.keys();
  while(it.hasNext()){
   String answer=it.next();Set<String> a=tokens(answer);int hits=0;
   for(String t:q)if(a.contains(t))hits++;
   double s=hits/(double)q.size()+0.35*hits/Math.max(1,a.size());
   if(s>score){score=s;best=answer;}
  }
  return score>=0.75?best:null;
 }
 String file(String answer){return records.optString(answer,"");}
}
