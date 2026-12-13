use adw::prelude::*;
use gtk::{gdk, gio, glib};
use serde::Deserialize;
use serde_json::{Value, json};

#[derive(Debug, Deserialize, PartialEq)]
pub struct Transfer {
    pub transfer_id: String,
    pub name: String,
    pub size: u64,
    pub bytes: u64,
    pub direction: String,
    pub state: String,
    pub error: Option<String>,
}

#[derive(Clone)]
pub struct FileCard {
    pub widget: gtk::Box,
    rows: gtk::Box,
    send: gtk::Button,
    status: gtk::Label,
    transfers: std::rc::Rc<std::cell::RefCell<Vec<Transfer>>>,
}

impl FileCard {
    pub fn new(window: &adw::ApplicationWindow) -> Self {
        let widget = gtk::Box::new(gtk::Orientation::Vertical, 8);
        widget.add_css_class("overview-card");
        let title = gtk::Label::new(Some("File transfers"));
        title.add_css_class("heading");
        title.set_xalign(0.0);
        widget.append(&title);
        let send = gtk::Button::with_label("Choose files…");
        send.set_halign(gtk::Align::Start);
        send.set_sensitive(false);
        widget.append(&send);
        let status = gtk::Label::new(Some("Connect over Wi-Fi to send files"));
        status.set_xalign(0.0);
        status.set_wrap(true);
        widget.append(&status);
        let rows = gtk::Box::new(gtk::Orientation::Vertical, 8);
        widget.append(&rows);
        let card = Self {
            widget,
            rows,
            send,
            status,
            transfers: Default::default(),
        };

        let picker_window = window.clone();
        let status = card.status.clone();
        card.send.connect_clicked(move |_| {
            let chooser = gtk::FileDialog::builder()
                .title("Send files to Android")
                .build();
            let status = status.clone();
            chooser.open_multiple(
                Some(&picker_window),
                gio::Cancellable::NONE,
                move |result| {
                    if let Ok(files) = result {
                        let selected = (0..files.n_items())
                            .filter_map(|index| files.item(index)?.downcast::<gio::File>().ok());
                        send_files(selected, &status);
                    }
                },
            );
        });

        let target = gtk::DropTarget::new(gdk::FileList::static_type(), gdk::DragAction::COPY);
        let status = card.status.clone();
        let send = card.send.clone();
        target.connect_drop(move |_, value, _, _| {
            if !send.is_sensitive() {
                return false;
            }
            match value.get::<gdk::FileList>() {
                Ok(files) => {
                    send_files(files.files(), &status);
                    true
                }
                Err(_) => false,
            }
        });
        card.widget.add_controller(target);
        card
    }

    pub fn wifi(&self, active: bool) {
        if self.send.is_sensitive() != active {
            self.status.set_label(if active {
                "You can also drop files here"
            } else {
                "Connect over Wi-Fi to send files"
            });
        }
        self.send.set_sensitive(active);
    }

    pub fn update(&self, transfers: Vec<Transfer>) {
        if *self.transfers.borrow() == transfers {
            return;
        }
        while let Some(child) = self.rows.first_child() {
            self.rows.remove(&child);
        }
        for transfer in transfers.iter().rev() {
            let row = gtk::Box::new(gtk::Orientation::Vertical, 4);
            let direction = if transfer.direction == "receive" {
                "From phone"
            } else {
                "To phone"
            };
            let label = gtk::Label::new(Some(&format!("{direction} · {}", transfer.name)));
            label.set_xalign(0.0);
            label.set_wrap(true);
            row.append(&label);
            let detail =
                gtk::Label::new(Some(transfer.error.as_deref().unwrap_or(&transfer.state)));
            detail.set_xalign(0.0);
            detail.set_wrap(true);
            row.append(&detail);
            let progress = gtk::ProgressBar::new();
            progress.set_fraction(if transfer.size > 0 {
                (transfer.bytes as f64 / transfer.size as f64).min(1.0)
            } else if transfer.state == "done" {
                1.0
            } else {
                0.0
            });
            row.append(&progress);
            let actions = gtk::Box::new(gtk::Orientation::Horizontal, 8);
            if transfer.direction == "receive" && transfer.state == "offered" {
                actions.append(&action("Accept", "file.accept", transfer, &self.status));
            }
            if matches!(
                transfer.state.as_str(),
                "offered" | "waiting" | "streaming" | "verifying"
            ) {
                actions.append(&action("Cancel", "file.cancel", transfer, &self.status));
            }
            row.append(&actions);
            self.rows.append(&row);
        }
        *self.transfers.borrow_mut() = transfers;
    }
}

fn action(
    label: &str,
    method: &'static str,
    transfer: &Transfer,
    status: &gtk::Label,
) -> gtk::Button {
    let button = gtk::Button::with_label(label);
    let id = transfer.transfer_id.clone();
    let status = status.clone();
    button.connect_clicked(move |button| {
        button.set_sensitive(false);
        let button = button.clone();
        let status = status.clone();
        let params = json!({"transfer_id": id});
        glib::spawn_future_local(async move {
            if let Err(error) = crate::ipc::request_from_ui::<Value>(method, params).await {
                status.set_label(&error);
                button.set_sensitive(true);
            }
        });
    });
    button
}

fn send_files(files: impl IntoIterator<Item = gio::File>, status: &gtk::Label) {
    let paths: Vec<_> = files.into_iter().map(|file| file.path()).collect();
    let status = status.clone();
    glib::spawn_future_local(async move {
        for path in paths {
            let Some(path) = path.as_ref().and_then(|path| path.to_str()) else {
                status.set_label("Choose a local file with a UTF-8 path");
                continue;
            };
            status.set_label("Preparing file…");
            match crate::ipc::request_from_ui::<Value>("file.send", json!({"path": path})).await {
                Ok(_) => status.set_label("Waiting for the phone"),
                Err(error) => status.set_label(&error),
            }
        }
    });
}
