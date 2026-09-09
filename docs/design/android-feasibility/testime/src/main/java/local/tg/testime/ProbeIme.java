package local.tg.testime;
import android.inputmethodservice.InputMethodService;
import android.view.View;
import android.view.inputmethod.InputConnection;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Deterministic InputConnection probe; not a real pinyin engine. No network or logging. */
public class ProbeIme extends InputMethodService {
    @Override public boolean onEvaluateFullscreenMode() { return false; }
    @Override public View onCreateInputView() {
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(12,12,12,(int)(48*getResources().getDisplayMetrics().density));panel.setBackgroundColor(0xffe8def8);
        TextView title=new TextView(this);title.setText("IME probe / Chinese composition");title.setTextColor(0xff21005d);panel.addView(title);
        String[] labels={"Compose","Candidate","Commit","Newline","Delete","Hide"};
        for(int start=0;start<labels.length;start+=3){LinearLayout row=new LinearLayout(this);panel.addView(row);for(int i=start;i<start+3;i++){final int action=i;Button b=new Button(this);b.setText(labels[i]);b.setMinHeight((int)(56*getResources().getDisplayMetrics().density));row.addView(b,new LinearLayout.LayoutParams(0,-2,1));b.setOnClickListener(v->{InputConnection c=getCurrentInputConnection();if(c==null)return;switch(action){case 0:c.setComposingText("nihao",1);break;case 1:c.setComposingText("你好",1);break;case 2:c.commitText("你好",1);break;case 3:c.commitText("\n",1);break;case 4:c.deleteSurroundingText(1,0);break;case 5:requestHideSelf(0);break;}});}}
        return panel;
    }
}
