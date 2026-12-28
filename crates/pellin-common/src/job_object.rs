//! Belt-and-suspenders child process teardown (ADR-001).
//!
//! On Windows, attaches the spawned `pellin --engine` worker to a non-inherited
//! Win32 Job Object with `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` so the kernel
//! terminates the worker immediately if the supervisor crashes.
//! On Unix, the worker's `stdin`-EOF watchdog terminates the worker immediately
//! when the supervisor's pipe handle closes.

use std::io;
use std::process::Child;

/// RAII handle keeping the OS process-group / job-object teardown guard alive.
#[derive(Debug)]
pub struct ChildTeardownGuard {
    #[cfg(windows)]
    job: windows_sys::Win32::Foundation::HANDLE,
}

// SAFETY: A Win32 Job Object HANDLE is a process-wide kernel handle with no
// thread affinity; closing it from another thread is well-defined.
#[cfg(windows)]
unsafe impl Send for ChildTeardownGuard {}

impl ChildTeardownGuard {
    /// Creates a new teardown guard and assigns `child` to it on Windows.
    #[cfg(windows)]
    pub fn attach(child: &Child) -> io::Result<Self> {
        use std::os::windows::io::AsRawHandle;
        use windows_sys::Win32::Foundation::CloseHandle;
        use windows_sys::Win32::System::JobObjects::{
            AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation,
            SetInformationJobObject, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
            JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
        };

        // SAFETY: CreateJobObjectW with null security attributes creates a
        // non-inherited anonymous job object owned by this process.
        let job = unsafe { CreateJobObjectW(std::ptr::null(), std::ptr::null()) };
        if job.is_null() {
            return Err(io::Error::last_os_error());
        }

        let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = unsafe { std::mem::zeroed() };
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        let info_len = u32::try_from(std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>())
            .expect("JOBOBJECT_EXTENDED_LIMIT_INFORMATION size fits in u32");

        let ok = unsafe {
            SetInformationJobObject(
                job,
                JobObjectExtendedLimitInformation,
                (&raw const info).cast(),
                info_len,
            )
        };
        if ok == 0 {
            let err = io::Error::last_os_error();
            unsafe { CloseHandle(job) };
            return Err(err);
        }

        let assigned = unsafe { AssignProcessToJobObject(job, child.as_raw_handle()) };
        if assigned == 0 {
            let err = io::Error::last_os_error();
            unsafe { CloseHandle(job) };
            return Err(err);
        }

        Ok(Self { job })
    }

    /// No-op on non-Windows targets; stdin-EOF watchdog handles worker exit.
    #[cfg(not(windows))]
    pub fn attach(_child: &Child) -> io::Result<Self> {
        Ok(Self {})
    }
}

#[cfg(windows)]
impl Drop for ChildTeardownGuard {
    fn drop(&mut self) {
        use windows_sys::Win32::Foundation::CloseHandle;
        if !self.job.is_null() {
            unsafe { CloseHandle(self.job) };
        }
    }
}
