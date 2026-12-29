//! Helpers converting `protocol::InternalResponse` into the JNI `Object[]`
//! shape expected by `RustyBrowserWebViewClient.shouldInterceptRequest`:
//! `[status: String, contentType: String, csp: String, cacheControl: String, xFrameOptions: String, body: byte[]]`.

use jni::JNIEnv;
use jni::objects::{JObject, JObjectArray, JString};
use jni::sys::jobjectArray;

use crate::protocol::InternalResponse;

fn header_value<'a>(res: &'a InternalResponse, name: &str) -> &'a str {
    res.headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(name))
        .map(|(_, v)| v.as_str())
        .unwrap_or("")
}

pub fn into_jni_array<'local>(
    env: &mut JNIEnv<'local>,
    res: InternalResponse,
) -> jni::errors::Result<jobjectArray> {
    let status_str = env.new_string(res.status.to_string())?;
    let mime_str = env.new_string(&res.content_type)?;
    let csp_str = env.new_string(header_value(&res, "Content-Security-Policy"))?;
    let cache_str = env.new_string(header_value(&res, "Cache-Control"))?;
    let xfo_str = env.new_string(header_value(&res, "X-Frame-Options"))?;
    let body_bytes = env.byte_array_from_slice(&res.body)?;

    let obj_class = env.find_class("java/lang/Object")?;
    let arr: JObjectArray<'local> = env.new_object_array(6, obj_class, JObject::null())?;

    let items: [JObject; 6] = [
        JString::from(status_str).into(),
        JString::from(mime_str).into(),
        JString::from(csp_str).into(),
        JString::from(cache_str).into(),
        JString::from(xfo_str).into(),
        body_bytes.into(),
    ];
    for (idx, item) in items.into_iter().enumerate() {
        env.set_object_array_element(&arr, idx as i32, item)?;
    }

    Ok(arr.into_raw())
}
