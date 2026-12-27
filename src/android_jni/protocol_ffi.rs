//! Helpers converting `protocol::InternalResponse` into the JNI `Object[]`
//! shape expected by `GunwaleWebViewClient.shouldInterceptRequest`:
//! `[status: String, contentType: String, csp: String, body: byte[]]`.

use jni::JNIEnv;
use jni::objects::{JObject, JObjectArray, JString};
use jni::sys::jobjectArray;

use crate::protocol::InternalResponse;

pub fn into_jni_array<'local>(
    env: &mut JNIEnv<'local>,
    res: InternalResponse,
) -> jni::errors::Result<jobjectArray> {
    let status_str = env.new_string(res.status.to_string())?;
    let mime_str = env.new_string(&res.content_type)?;
    let csp_val = res
        .headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case("Content-Security-Policy"))
        .map(|(_, v)| v.as_str())
        .unwrap_or("");
    let csp_str = env.new_string(csp_val)?;
    let body_bytes = env.byte_array_from_slice(&res.body)?;

    let obj_class = env.find_class("java/lang/Object")?;
    let arr: JObjectArray<'local> = env.new_object_array(4, obj_class, JObject::null())?;

    let s0: JObject = JString::from(status_str).into();
    let s1: JObject = JString::from(mime_str).into();
    let s2: JObject = JString::from(csp_str).into();
    let s3: JObject = body_bytes.into();

    env.set_object_array_element(&arr, 0, s0)?;
    env.set_object_array_element(&arr, 1, s1)?;
    env.set_object_array_element(&arr, 2, s2)?;
    env.set_object_array_element(&arr, 3, s3)?;

    Ok(arr.into_raw())
}
