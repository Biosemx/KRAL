package me.aap.fermata.addon.web;

import static android.view.View.GONE;

import android.view.View;
import android.widget.EditText;

import me.aap.utils.ui.fragment.ActivityFragment;
import me.aap.utils.ui.view.ToolBarView;

public class WebToolBarMediator implements ToolBarView.Mediator {
	private static final WebToolBarMediator instance = new WebToolBarMediator();

	public static WebToolBarMediator getInstance() {
		return instance;
	}

	@Override
	public void enable(ToolBarView tb, ActivityFragment f) {
		if (tb != null) tb.setVisibility(GONE);
	}

	public void setAddress(ToolBarView tb, String addr) {
		if (tb == null) return;
		tb.setVisibility(GONE);
		EditText et = tb.findViewById(R.id.browser_addr);
		if (et != null) et.setText(addr);
	}

	public void setButtonsVisibility(ToolBarView tb, boolean back, boolean forward) {
		if (tb == null) return;
		tb.setVisibility(GONE);
		View backBtn = tb.findViewById(me.aap.utils.R.id.tool_bar_back_button);
		View fwdBtn = tb.findViewById(R.id.browser_forward);
		if (backBtn != null) backBtn.setVisibility(GONE);
		if (fwdBtn != null) fwdBtn.setVisibility(GONE);
	}
}
