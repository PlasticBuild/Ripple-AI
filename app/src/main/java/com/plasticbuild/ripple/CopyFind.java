package com.plasticbuild.ripple;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.*;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import java.util.*;

/** Find uses the frozen Copy Text words; opening the keyboard never requests another scan. */
public final class CopyFind {
 private final View view;
 private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
 private final RectF button=new RectF(),box=new RectF();
 private final int[] origin=new int[2];
 private final CopySelectionState state;
 private List<?> words=Collections.emptyList();
 private List<CopyFindIndex.Hit> hits=Collections.emptyList();
 private String query="";private int active;
 private boolean pressed;
 private Dialog dialog;private TextView count;private Button previous,next;
 private Shader shader;private int top,bottom;private float right,shaderY=Float.NaN;
 public CopyFind(View view,CopySelectionState state){this.view=view;this.state=state;}
 private int dp(int n){return Math.round(n*view.getResources().getDisplayMetrics().density);}
 private List<?> currentWords(){return state.getRecognizedWords();}
 private void refresh(){
  words=Arrays.asList(currentWords().toArray());hits=CopyFindIndex.matches(words,query);active=hits.isEmpty()?0:Math.min(active,hits.size()-1);updateCount();view.invalidate();
 }
 private boolean sameWords(List<?> latest){int i=0;if(latest.size()!=words.size())return false;for(Object word:latest)if(word!=words.get(i++))return false;return true;}
 private void updateCount(){
  if(count!=null)count.setText(query.trim().isEmpty()?"Enter text to find":hits.isEmpty()?"No matches":(active+1)+" / "+hits.size());
  if(previous!=null)previous.setEnabled(!hits.isEmpty());if(next!=null)next.setEnabled(!hits.isEmpty());
 }
 private void placeButton(){float width=Math.min(dp(88),Math.max(dp(56),view.getWidth()/3f)),y=ThemeSupport.controlTop(view.getContext());button.set(Math.max(dp(16),view.getWidth()-dp(16)-width),y,view.getWidth()-dp(16),y+dp(48));}
 public void draw(Canvas canvas){
  placeButton();Context c=view.getContext();
  List<?> latest=currentWords();if(!query.isEmpty()&&!sameWords(latest))refresh();
  view.getLocationOnScreen(origin);paint.setShader(null);paint.setStrokeWidth(dp(2));
  for(int i=0;i<hits.size();i++)for(int index:hits.get(i).indices){
   if(index<0||index>=words.size())continue;
   try{
    RectF source=((OcrWord)words.get(index)).bounds();box.set(source);box.offset(-origin[0],-origin[1]);box.inset(-dp(2),-dp(2));
    paint.setStyle(Paint.Style.FILL);paint.setColor((ThemeSupport.accent(c)&0xffffff)|(i==active?0x70000000:0x28000000));canvas.drawRoundRect(box,dp(4),dp(4),paint);
    if(i==active){paint.setStyle(Paint.Style.STROKE);paint.setColor(ThemeSupport.accent(c));canvas.drawRoundRect(box,dp(4),dp(4),paint);}
   }catch(RuntimeException ignored){}
  }
  int a=ThemeSupport.glassTop(c),b=ThemeSupport.glassBottom(c);
  if(shader==null||top!=a||bottom!=b||right!=button.right||shaderY!=button.top){shaderY=button.top;top=a;bottom=b;right=button.right;shader=new LinearGradient(button.left,button.top,button.right,button.bottom,a,b,Shader.TileMode.CLAMP);}
  paint.setStyle(Paint.Style.FILL);paint.setShader(shader);canvas.drawRoundRect(button,dp(24),dp(24),paint);paint.setShader(null);
  paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(Math.max(1,dp(1)));paint.setColor(ThemeSupport.glassOutline(c));canvas.drawRoundRect(button,dp(24),dp(24),paint);
  paint.setStyle(Paint.Style.FILL);paint.setColor(ThemeSupport.text(c));paint.setTextSize(dp(15));paint.setTextAlign(Paint.Align.CENTER);
  canvas.drawText("Find",button.centerX(),button.centerY()-(paint.ascent()+paint.descent())/2,paint);paint.setTextAlign(Paint.Align.LEFT);
 }
 public boolean contains(float x,float y){placeButton();return button.contains(x,y);}
 public boolean touch(MotionEvent event){
  placeButton();int action=event.getActionMasked();
  if(action==MotionEvent.ACTION_DOWN){pressed=button.contains(event.getX(),event.getY());return pressed;}
  if(!pressed)return false;
  if(action==MotionEvent.ACTION_UP){pressed=false;if(button.contains(event.getX(),event.getY()))show();}
  else if(action==MotionEvent.ACTION_CANCEL)pressed=false;
  return true;
 }
 private Button action(Context context,String text,Runnable run){Button b=new Button(context);b.setText(text);b.setAllCaps(false);b.setTextColor(ThemeSupport.text(context));b.setBackground(ThemeSupport.glassDrawable(context));b.setOnClickListener(v->run.run());return b;}
 public void show(){
  if(dialog!=null&&dialog.isShowing())return;
  if(!view.isAttachedToWindow())return;
  Context c=view.getContext();if(c instanceof Activity&&(((Activity)c).isFinishing()||((Activity)c).isDestroyed()))return;
  state.clearSelection();
  view.invalidate();final Dialog opened=new Dialog(c,ThemeSupport.dialogTheme(c));dialog=opened;
  LinearLayout panel=new LinearLayout(c);panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(12),dp(8),dp(12),dp(8));panel.setBackground(ThemeSupport.glassDrawable(c));
  LinearLayout header=new LinearLayout(c);header.setGravity(Gravity.CENTER_VERTICAL);
  Button close=ThemeSupport.closeButton(c,()->opened.dismiss());header.addView(close,new LinearLayout.LayoutParams(dp(48),dp(48)));
  TextView heading=new TextView(c);heading.setText("Find text");heading.setTextSize(18);heading.setTextColor(ThemeSupport.text(c));header.addView(heading,new LinearLayout.LayoutParams(0,-2,1));panel.addView(header);
  EditText input=new EditText(c);input.setSingleLine(true);input.setHint("Find on this screen");input.setTextColor(ThemeSupport.text(c));input.setHintTextColor((ThemeSupport.text(c)&0xffffff)|0x99000000);input.setBackground(ThemeSupport.glassDrawable(c));input.setPadding(dp(12),dp(8),dp(12),dp(8));input.setText(query);panel.addView(input,new LinearLayout.LayoutParams(-1,dp(48)));
  LinearLayout navigation=new LinearLayout(c);navigation.setGravity(Gravity.CENTER_VERTICAL);
  previous=action(c,"Previous",()->step(-1));next=action(c,"Next",()->step(1));count=new TextView(c);count.setTextColor(ThemeSupport.text(c));count.setGravity(Gravity.CENTER);count.setTextSize(13);
  navigation.addView(previous,new LinearLayout.LayoutParams(0,dp(48),1));navigation.addView(count,new LinearLayout.LayoutParams(0,-2,1));navigation.addView(next,new LinearLayout.LayoutParams(0,dp(48),1));panel.addView(navigation);
  Button clear=action(c,"Clear",()->input.setText(""));panel.addView(clear,new LinearLayout.LayoutParams(-1,dp(48)));
  input.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int start,int before,int after){}public void onTextChanged(CharSequence s,int start,int before,int after){query=s.toString();active=0;refresh();}public void afterTextChanged(Editable e){}});
  NativeAppFontBinding.bind(panel);
  dialog.setContentView(panel);Window window=dialog.getWindow();
  if(!(c instanceof Activity))window.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
  window.setBackgroundDrawableResource(android.R.color.transparent);WindowBackdropBlur.install(window);window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);window.setGravity(Gravity.TOP|Gravity.CENTER_HORIZONTAL);
  window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
  WindowManager.LayoutParams attributes=window.getAttributes();attributes.y=ThemeSupport.controlTop(c)+dp(48);window.setAttributes(attributes);
  opened.setOnDismissListener(d->{if(dialog==opened)clearDialogState();});
  try{opened.show();window.setLayout(Math.max(dp(240),Math.min(dp(400),view.getWidth()-dp(32))),-2);input.requestFocus();refresh();}
  catch(RuntimeException error){if(dialog==opened)clearDialogState();try{opened.dismiss();}catch(RuntimeException ignored){}android.util.Log.w("CircleFind","Find dialog could not open",error);}
 }
 private void clearDialogState(){dialog=null;count=null;previous=next=null;query="";active=0;pressed=false;hits=Collections.emptyList();words=Collections.emptyList();view.invalidate();}
 private void step(int direction){if(hits.isEmpty())return;active=(active+direction+hits.size())%hits.size();updateCount();view.invalidate();}
 public void close(){pressed=false;Dialog opened=dialog;clearDialogState();if(opened!=null)try{opened.dismiss();}catch(RuntimeException ignored){}}
}
