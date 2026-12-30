package com.fongmi.aiagent;

import android.app.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.core.view.*;
import com.bumptech.glide.Glide;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import okhttp3.HttpUrl;

public abstract class AgentActivity extends AppCompatActivity {
    private static final int BG=0xff211f1e, PANEL=0xff35312d, GOLD=0xffd8c7ae, WHITE=0xfff3ede3, SUB=0xffc9c2ba;
    private LinearLayout root, body, composer;
    private ScrollView scroll;
    private EditText input;
    private Settings settings;
    private Finder finder;
    private Finder.State state;
    private String query="";
    private int position;
    private boolean detail;
    private TextView send;
    protected abstract AiAgentHost host();

    private int dp(int v) { return Math.round(v*getResources().getDisplayMetrics().density); }

    private LinearLayout box(boolean row) {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(row ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        if (row) v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    private void round(View v, int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        v.setBackground(d);
    }

    private TextView text(LinearLayout parent, String label, int size, int color) {
        TextView v = new TextView(this);
        v.setText(label);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setLineSpacing(dp(3),1);
        v.setPadding(dp(6),dp(6),dp(6),dp(6));
        parent.addView(v);
        return v;
    }

    private TextView button(LinearLayout parent, String label, Runnable action) {
        TextView v = text(parent,label,15,GOLD);
        v.setGravity(Gravity.CENTER);
        v.setMinHeight(dp(48));
        v.setMinWidth(dp(48));
        v.setOnClickListener(x -> action.run());
        return v;
    }

    private EditText field(LinearLayout parent, String hint) {
        EditText v = new EditText(this);
        v.setHint(hint);
        v.setHintTextColor(SUB);
        v.setTextColor(WHITE);
        v.setTextSize(15);
        v.setSingleLine();
        v.setSaveEnabled(false);
        v.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        parent.addView(v);
        return v;
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        settings = Settings.read(this);
        root = box(false);
        root.setBackgroundColor(BG);
        WindowCompat.setDecorFitsSystemWindows(getWindow(),false);
        ViewCompat.setOnApplyWindowInsetsListener(root,(v,i)->{
            var b=i.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(b.left,b.top,b.right,b.bottom);
            return i;
        });
        setContentView(root);
        WindowCompat.getInsetsController(getWindow(),root).setAppearanceLightStatusBars(false);
        getOnBackPressedDispatcher().addCallback(this,new OnBackPressedCallback(true) {
            public void handleOnBackPressed() { back(); }
        });
        composer=box(true);
        composer.setPadding(dp(12),dp(8),dp(8),dp(8));
        round(composer,PANEL,20);
        input=field(composer,"描述想找的影片");
        input.setSingleLine(false);
        input.setMaxLines(4);
        input.setBackground(null);
        input.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        send=button(composer,"发送",()->submit(input.getText().toString().trim()));
        page(null);
    }

    private void back() { if (detail) page(null); else finish(); }

    private void page(Finder.Hit hit) {
        if (hit!=null) position=scroll.getScrollY();
        detail=hit!=null;
        root.removeAllViews();
        LinearLayout bar=box(true);
        root.addView(bar,-1,dp(56));
        button(bar,"‹",this::back).setTextSize(30);
        text(bar,detail?"影片详情":"AI 找片",19,WHITE).setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        if (!detail) button(bar,"模型设置",this::configure);
        scroll=new ScrollView(this);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        body=box(false);
        body.setPadding(dp(14),dp(8),dp(14),dp(24));
        scroll.addView(body);
        if (detail) {
            film(hit,true);
            section("匹配说明",hit.reason());
            section("剧情简介",hit.film().intro().isEmpty()?"暂无简介":hit.film().intro());
            section("命中来源",hit.site().name());
        } else {
            root.addView(composer,-1,-2);
            render();
            scroll.post(()->scroll.scrollTo(0,position));
        }
    }

    private void section(String title,String value) {
        text(body,"\n"+title,16,GOLD);
        text(body,value,15,WHITE);
    }

    private void film(Finder.Hit hit,boolean large) {
        var film=hit.film();
        LinearLayout row=box(true), info=box(false);
        row.setPadding(0,dp(10),0,dp(10));
        body.addView(row);
        ImageView poster=new ImageView(this);
        row.addView(poster,dp(large?92:46),dp(large?138:69));
        poster.setBackgroundColor(PANEL);
        if (film.poster().startsWith("https://") || film.poster().startsWith("http://"))
            Glide.with(this).load(film.poster()).centerCrop().into(poster);
        row.addView(info,new LinearLayout.LayoutParams(0,-2,1));
        text(info,film.title(),large?21:17,WHITE);
        text(info,film.year()+"  "+film.type(),13,SUB);
        if (!large) {
            text(info,hit.reason(),14,WHITE);
            text(info,hit.site().name()+"   查看详情 ›",13,GOLD);
            row.setOnClickListener(v->page(hit));
        }
    }

    private void render() {
        if (detail) return;
        body.removeAllViews();
        input.setEnabled(settings!=null);
        send.setEnabled(settings!=null);
        composer.setAlpha(settings==null?0.5f:1);
        if (state==null) {
            text(body,"用一句话描述想看的影片，我会提出片名，再到你的片源里核对。",16,WHITE);
            text(body,"每次独立查找，不沿用上一次条件。",13,SUB);
            if (settings==null) {
                section("AI 找片尚未启用","配置 OpenAI 兼容模型后即可开启。");
                round(button(body,"配置模型并启用",this::configure),PANEL,24);
            } else {
                for (String q:new String[]{"找一部 90 分钟左右、不太吓人的悬疑片","找一部悬疑片，必须 90 分钟以内"})
                    button(body,q,()->{input.setText(q);input.setSelection(q.length());});
            }
            return;
        }
        TextView bubble=text(body,query,15,BG);
        var params=new LinearLayout.LayoutParams(-2,-2);
        params.gravity=Gravity.END;
        params.leftMargin=dp(32);
        bubble.setLayoutParams(params);
        bubble.setPadding(dp(14),dp(10),dp(14),dp(10));
        round(bubble,GOLD,18);
        text(body,state.status(),14,SUB);
        if (!state.done()) button(body,"取消本次查找",()->{
            stopSearch();
            state=new Finder.State(state.hits(),"已取消",true,false);
            render();
        });
        if (state.retry()) button(body,"重试",()->submit(query));
        String[] labels={"符合","接近","条件未知"};
        for(int i=0;i<labels.length;i++){
            boolean first=true;
            for(var hit:state.hits()) if(hit.group()==i){
                if(first) text(body,labels[i],16,GOLD);
                first=false;
                film(hit,false);
            }
        }
    }

    private void stopSearch() {
        if(finder!=null) finder.cancel();
        finder=null;
    }

    private void submit(String q) {
        if(settings==null || q.isEmpty()) return;
        stopSearch();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(),0);
        query=q;
        position=0;
        scroll.scrollTo(0,0);
        state=new Finder.State(java.util.List.of(),"模型正在理解描述…",false,false);
        render();
        int id=++generation;
        finder=new Finder(host(),s->runOnUiThread(()->{
            if(finder==null || id!=generation) return;
            state=s;
            render();
        }));
        finder.start(settings.url(),settings.token(),settings.model(),q);
    }

    private int generation;
    @Override protected void onDestroy() { stopSearch(); super.onDestroy(); }

    private void configure() {
        BottomSheetDialog dialog=new BottomSheetDialog(this);
        ScrollView viewport=new ScrollView(this);
        LinearLayout sheet=box(false);
        viewport.addView(sheet);
        sheet.setPadding(dp(18),dp(20),dp(18),dp(24));
        round(sheet,PANEL,24);
        text(sheet,"AI 模型设置",19,WHITE);
        EditText url=field(sheet,"接口地址，例如 https://example.com/v1");
        EditText model=field(sheet,"模型名称");
        EditText key=field(sheet,"API Key");
        key.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if(settings!=null){
            url.setText(settings.url());
            model.setText(settings.model());
            key.setHint("密钥已保存，留空沿用原密钥");
        }
        text(sheet,"仅在发送或重试时向所配模型发送本次描述。片源收到候选片名，再按影片 ID 核对详情。不会向模型发送订阅地址、历史、收藏或账号数据。",14,SUB);
        CheckBox consent=new CheckBox(this);
        consent.setText("我了解并同意以上发送范围");
        consent.setTextColor(WHITE);
        sheet.addView(consent);
        TextView save=button(sheet,settings==null?"启用 AI 找片":"保存设置",()->{
            String base=url.getText().toString().trim(), name=model.getText().toString().trim(), secret=key.getText().toString().trim();
            HttpUrl parsed=HttpUrl.parse(base);
            if(parsed==null || !parsed.isHttps() || !parsed.username().isEmpty() || !parsed.password().isEmpty()
                    || parsed.query()!=null || parsed.fragment()!=null){url.setError("请输入 HTTPS 接口根地址");return;}
            if(name.isEmpty()){model.setError("请输入模型名称");return;}
            if(secret.isEmpty() && settings!=null && settings.url().equals(base)) secret=settings.token();
            if(secret.isEmpty()){key.setError("请输入密钥");return;}
            try {
                Settings next=new Settings(base,name,secret);
                next.save(this);
                settings=next;
                reset(dialog);
            } catch(Exception e){key.setError("无法安全保存配置");}
        });
        save.setEnabled(false);
        save.setAlpha(.4f);
        consent.setOnCheckedChangeListener((v,on)->{save.setEnabled(on);save.setAlpha(on?1:.4f);});
        if(settings!=null) button(sheet,"关闭 AI 并清除配置",()->{
            if(Settings.file(this).exists() && !Settings.file(this).delete()){key.setError("清除失败");return;}
            settings=null;
            reset(dialog);
        });
        dialog.setContentView(viewport);
        dialog.show();
        dialog.getBehavior().setState(com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
    }

    private void reset(Dialog dialog) {
        stopSearch();
        input.setText("");
        state=null;
        render();
        dialog.dismiss();
    }
}
