package top.niunaijun.blackboxa.view.gms

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Switch
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import cbfg.rvadapter.RVAdapter
import com.afollestad.materialdialogs.MaterialDialog
import top.niunaijun.blackboxa.R
import top.niunaijun.blackboxa.bean.GmsBean
import top.niunaijun.blackboxa.databinding.ActivityGmsBinding
import top.niunaijun.blackboxa.util.InjectionUtil
import top.niunaijun.blackboxa.util.inflate
import top.niunaijun.blackboxa.util.toast
import top.niunaijun.blackboxa.view.base.LoadingActivity


class GmsManagerActivity : LoadingActivity() {

    private lateinit var viewModel: GmsViewModel

    private lateinit var mAdapter: RVAdapter<GmsBean>

    private val viewBinding: ActivityGmsBinding by inflate()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(viewBinding.root)
        initToolbar(viewBinding.toolbarLayout.toolbar, R.string.gms_manager, true)
        initRecyclerView()
        initViewModel()
    }

    private fun initViewModel() {
        viewModel = ViewModelProvider(this, InjectionUtil.getGmsFactory())[GmsViewModel::class.java]
        showLoading()

        viewBinding.retrySpaces.setOnClickListener {
            showLoading()
            viewModel.getInstalledUser()
        }
        viewModel.mInstalledLiveData.observe(this) { spaces ->
            hideLoading()
            mAdapter.setItems(spaces)
            val empty = spaces.isNullOrEmpty()
            viewBinding.retrySpaces.visibility = if (empty) View.VISIBLE else View.GONE
            viewBinding.recyclerView.visibility = if (empty) View.GONE else View.VISIBLE
            if (empty) {
                viewBinding.authenticatorStatus.setText(R.string.gms_spaces_empty)
            } else {
                viewModel.loadAuthenticatorTypes()
            }
        }

        // The authenticator starts sign-in. Its presence cannot confirm check-in.
        viewModel.authenticatorTypesLiveData.observe(this) { types ->
            if (viewModel.mInstalledLiveData.value.isNullOrEmpty()) return@observe
            viewBinding.authenticatorStatus.setText(
                if (types.orEmpty().contains("com.google")) R.string.gms_authenticator_found
                else R.string.gms_authenticator_unconfirmed
            )
        }

        viewModel.mUpdateInstalledLiveData.observe(this) { result ->
            if (result == null) {
                return@observe
            }

            // Re-read the actual Space after success or a partial failure.
            // Re-delivery of LiveData must never flip a switch a second time.
            viewModel.mUpdateInstalledLiveData.value = null
            viewModel.getInstalledUser()
            if (result.success) {
                toast(result.msg)
            } else {
                MaterialDialog(this).show {
                    title(R.string.gms_manager)
                    message(text = result.msg)
                    positiveButton(R.string.done)
                }
            }
        }

        viewModel.getInstalledUser()
    }

    private fun initRecyclerView() {
        mAdapter = RVAdapter<GmsBean>(this, GmsAdapter()).bind(viewBinding.recyclerView)
            .setItemClickListener { view, item, _ ->
                val checkbox = view.findViewById<Switch>(R.id.checkbox)
                // Keep the last confirmed state on cancel, back and outside taps.
                checkbox.isChecked = item.isInstalledGms
                if (item.isInstalledGms) {
                    uninstallGms(item.userID)
                } else {
                    installGms(item.userID)
                }
            }
        viewBinding.recyclerView.layoutManager = LinearLayoutManager(this)

    }

    private fun installGms(userID: Int){
        MaterialDialog(this).show {
            title(R.string.enable_gms)
            message(R.string.enable_gms_hint)
            positiveButton(R.string.done){
                showLoading()
                viewModel.installGms(userID)
            }
            negativeButton(R.string.cancel)
        }
    }

    private fun uninstallGms(userID: Int){
        MaterialDialog(this).show {
            title(R.string.disable_gms)
            message(R.string.disable_gms_hint)
            positiveButton(R.string.done){
                showLoading()
                viewModel.uninstallGms(userID)
            }
            negativeButton(R.string.cancel)
        }
    }


    companion object{
        fun start(context: Context){
            val intent = Intent(context,GmsManagerActivity::class.java)
            context.startActivity(intent)
        }
    }
}