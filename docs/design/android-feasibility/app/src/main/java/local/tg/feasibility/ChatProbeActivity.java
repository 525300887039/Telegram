package local.tg.feasibility;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.*;
import android.text.Editable;
import android.text.TextWatcher;
import java.util.ArrayList;

/** Independent UI probe, not Telegram integration or a Material 3 implementation. */
public class ChatProbeActivity extends Activity {
    private EditText input;
    private ListView list;
    private final ArrayList<String> sent = new ArrayList<>();
    private android.content.SharedPreferences prefs;
    private BaseAdapter adapter;
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences("probe", MODE_PRIVATE);
        if (saved != null) { ArrayList<String> previous = saved.getStringArrayList("sent"); if (previous != null) sent.addAll(previous); }
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xfffdf7ff);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else { v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom()); }
            return insets;
        });
        TextView title = new TextView(this); title.setText("聊天原生验证 · 10,000 条模拟消息"); title.setTextSize(18); title.setPadding(dp(16),dp(16),dp(16),dp(16)); root.addView(title);
        list = new ListView(this); list.setId(1001); list.setTranscriptMode(ListView.TRANSCRIPT_MODE_NORMAL);
        adapter = new BaseAdapter() {
            public int getCount() { return 10000 + sent.size(); }
            public Object getItem(int position) { return position < 10000 ? "消息 " + position + " · 中文阅读与键盘切换验证" : sent.get(position-10000); }
            public long getItemId(int position) { return position; }
            public boolean hasStableIds() { return true; }
            public View getView(int position, View recycled, ViewGroup parent) {
                TextView row = recycled instanceof TextView ? (TextView) recycled : new TextView(ChatProbeActivity.this);
                row.setText((String)getItem(position)); row.setTextSize(16); row.setMinHeight(dp(64)); row.setPadding(dp(16),dp(12),dp(16),dp(12)); return row;
            }
        };
        list.setAdapter(adapter);root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout composer = new LinearLayout(this); input = new EditText(this); input.setId(1002); input.setHint("输入草稿后旋转、返回或重启"); input.setMaxLines(4); input.setMinHeight(dp(56)); input.setText(prefs.getString("draft", "")); composer.addView(input,new LinearLayout.LayoutParams(0,-2,1));
        Button send = new Button(this);send.setText("发送");send.setMinHeight(dp(56));send.setEnabled(input.getText().toString().trim().length()>0);composer.addView(send);
        input.addTextChangedListener(new TextWatcher(){ public void beforeTextChanged(CharSequence s,int start,int count,int after){} public void onTextChanged(CharSequence s,int start,int before,int count){send.setEnabled(s.toString().trim().length()>0);} public void afterTextChanged(Editable e){} });
        send.setOnClickListener(v->{String text=input.getText().toString().trim();if(text.isEmpty())return;sent.add(text);adapter.notifyDataSetChanged();input.setText("");prefs.edit().putString("draft","").apply();list.setSelection(adapter.getCount()-1);});
        root.addView(composer);setContentView(root);root.requestApplyInsets();
        if(saved==null)list.post(()->list.setSelectionFromTop(prefs.getInt("position",9999),prefs.getInt("offset",0)));
    }
    private void persist() { View first=list.getChildAt(0);prefs.edit().putString("draft",input.getText().toString()).putInt("position",list.getFirstVisiblePosition()).putInt("offset",first==null?0:first.getTop()).apply(); }
    @Override protected void onPause(){persist();super.onPause();}
    @Override protected void onSaveInstanceState(Bundle out){persist();out.putStringArrayList("sent",sent);super.onSaveInstanceState(out);}
}
