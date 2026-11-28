import { CommonModule } from '@angular/common';
import { Component, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { PortalStateService } from '../portal-state.service';

@Component({
  selector: 'app-parcels-tab',
  standalone: true,
  imports: [CommonModule, FormsModule],
  templateUrl: './parcels-tab.component.html',
})
export class ParcelsTabComponent {
  readonly state = inject(PortalStateService);
}
